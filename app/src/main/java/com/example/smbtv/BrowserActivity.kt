package com.example.smbtv

import android.content.Context
import android.content.Intent
import android.app.AlertDialog
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

class BrowserActivity : ComponentActivity() {

    companion object {
        const val EXTRA_SOURCE = "source"

        /** Folder to start in, relative to the share root; Back from here leaves the browser. */
        const val EXTRA_PATH = "path"

        /** Grace period before cover prefetch starts, so fast navigation never contends with it. */
        private const val PREFETCH_DELAY_MS = 1_200L
    }

    private lateinit var source: SmbSource
    private lateinit var store: Store
    private lateinit var crumbs: TextView
    private lateinit var folderTitle: TextView
    private lateinit var count: TextView
    private lateinit var loading: ProgressBar
    private lateinit var empty: TextView
    private lateinit var list: RecyclerView
    private lateinit var sortButton: TextView
    private lateinit var viewModeButton: TextView
    private lateinit var thumbnails: ThumbnailLoader

    /** Background job warming the current folder's subfolder covers; cancelled on navigation. */
    private var prefetchJob: Job? = null

    /** In-flight folder listing; a newer load or a Back makes its result irrelevant. */
    private var loadJob: Job? = null
    private var loadToken = 0

    /** Folder already queued for cover prefetch (path + cover setting) so revisits do no work. */
    private var prefetchedTarget: String? = null
    private val listAdapter = RowAdapter(onClick = ::onItemClick, onLongClick = ::toggleFavorite)
    private lateinit var gridAdapter: GridAdapter
    private var viewMode = ViewMode.LIST
    private var folderCovers = false

    /** Folder the browser was opened at (the share root, or a favorite). */
    private var root = ""

    /** Current directory, relative to the share root, "/"-separated. */
    private var path = ""
    private var entries: List<SmbEntry> = emptyList()
    private lateinit var sort: Sort
    private var loaded = false

    /**
     * Snapshots of the folders visited on the way down, so Back restores the parent from memory
     * instead of re-listing it over SMB. Order is bottom (share root) → top (current's parent).
     */
    private val history = ArrayDeque<DirSnapshot>()

    private class DirSnapshot(
        val path: String,
        val entries: List<SmbEntry>,
        val focusIndex: Int,
        val focusName: String?,
    )

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browser)

        store = Store(this)
        val id = intent.getStringExtra(EXTRA_SOURCE)
        source = store.sources().firstOrNull { it.id == id } ?: run {
            finish()
            return
        }

        crumbs = findViewById(R.id.crumbs)
        folderTitle = findViewById(R.id.folderTitle)
        count = findViewById(R.id.count)
        loading = findViewById(R.id.loading)
        empty = findViewById(R.id.empty)
        list = findViewById(R.id.list)
        sort = store.sort()
        sortButton = findViewById(R.id.sort)
        sortButton.setOnClickListener { showSortDialog() }
        viewModeButton = findViewById(R.id.viewMode)
        viewModeButton.setOnClickListener {
            setViewMode(if (viewMode == ViewMode.LIST) ViewMode.GRID else ViewMode.LIST)
        }
        viewMode = store.viewMode()
        folderCovers = store.folderCovers()
        thumbnails = newThumbnails(folderCovers)
        gridAdapter = GridAdapter(
            onClick = ::onItemClick,
            onLongClick = ::toggleFavorite,
            loader = thumbnails,
            scope = lifecycleScope,
        )
        applyLayoutManager(viewMode)

        // Back restores the parent folder from the in-memory history (no SMB request); from the
        // start folder it leaves.
        onBackPressedDispatcher.addCallback(this) {
            when {
                history.isNotEmpty() -> restore(history.removeLast())
                path == root -> finish()
                // Fallback for a path opened directly (should not normally happen).
                else -> load(path.substringBeforeLast('/', ""), focusName = path.substringAfterLast('/'))
            }
        }

        root = intent.getStringExtra(EXTRA_PATH).orEmpty()
        load(root)
    }

    override fun onResume() {
        super.onResume()

        // Pick up connection edits made on the start screen. If the server/share/credentials
        // changed, drop the old session and re-list so the corrected details take effect.
        val latest = store.sources().firstOrNull { it.id == source.id }
        if (latest == null) {
            finish()
            return
        }
        val retarget = latest.targetKey() != source.targetKey()
        source = latest
        if (retarget) {
            Smb.closeAll()
            history.clear()
            prefetchedTarget = null
        }

        // Rebuild the thumbnail loader when the folder-cover preference changed in Settings.
        val covers = store.folderCovers()
        if (retarget || covers != folderCovers) {
            folderCovers = covers
            thumbnails = newThumbnails(covers)
            gridAdapter = GridAdapter(
                onClick = ::onItemClick,
                onLongClick = ::toggleFavorite,
                loader = thumbnails,
                scope = lifecycleScope,
            )
            if (viewMode == ViewMode.GRID) list.adapter = gridAdapter
            prefetchedTarget = null
        }

        if (retarget) {
            loaded = false
            load(path)
            return
        }

        // Refresh resume markers after returning from the player, without hitting the network.
        if (loaded) {
            // Retry tiles/covers that failed while the player was tearing down its SMB reads.
            thumbnails.clearFailures()
            val focused = list.focusedChild?.let { list.getChildAdapterPosition(it) } ?: 0
            render()
            list.focusRow(focused)
            startCoverPrefetch()
        }
    }

    override fun onPause() {
        // Leaving this screen: abort every in-flight listing, cover probe and thumbnail read now,
        // before the next screen opens its own connection. This also happens when going to the
        // player, so nothing competes with it.
        stopBackgroundWork()
        super.onPause()
    }

    /**
     * Stops everything still working for the folder being left. Cancelling the coroutines only
     * flags them; a blocking SMB read cannot be interrupted, so the session is closed too, which
     * aborts those reads at the socket. The next folder opens a fresh session.
     */
    private fun stopBackgroundWork() {
        prefetchJob?.cancel()
        prefetchJob = null
        prefetchedTarget = null
        loadJob?.cancel()
        loadJob = null
        loadToken++
        if (::gridAdapter.isInitialized) gridAdapter.cancelLoads()
        Smb.closeAll()
    }

    /**
     * Loads [dir] over SMB. When [push] is given, the current folder's snapshot is pushed onto the
     * history only after the load succeeds, so a failed navigation never corrupts Back.
     */
    private fun load(dir: String, focusName: String? = null, push: DirSnapshot? = null) {
        // Stop the folder being left before listing the next one. The SMB call itself can't be
        // interrupted, but its result is ignored once a newer load starts.
        stopBackgroundWork()
        val token = loadToken
        loading.visibility = View.VISIBLE
        loadJob = lifecycleScope.launch {
            try {
                val all = withContext(Dispatchers.IO) { Smb.list(source, dir) }
                if (token != loadToken) return@launch
                if (push != null) history.addLast(push)
                path = dir
                entries = all
                    .filter { (it.isDir || it.isMedia) && !it.isHiddenFolderImage() }
                    .sortedWith(sort.comparator())
                loaded = true
                render()
                list.focusRow(entries.indexOfFirst { it.name == focusName }.coerceAtLeast(0))
                startCoverPrefetch()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token != loadToken) return@launch
                Toast.makeText(this@BrowserActivity, getString(R.string.could_not_open_folder, e.message), Toast.LENGTH_LONG).show()
                // Nothing to show if the start folder itself is gone (e.g. a renamed favorite folder).
                if (!loaded) finish()
            } finally {
                if (token == loadToken) loading.visibility = View.GONE
            }
        }
    }

    /** Captures the current folder and the focused row so Back can restore them instantly. */
    private fun snapshotCurrent(): DirSnapshot {
        val index = list.focusedChild?.let { list.getChildAdapterPosition(it) } ?: 0
        return DirSnapshot(path, entries, index, entries.getOrNull(index)?.name)
    }

    /** Restores a cached parent folder with no network access, keeping the previous focus. */
    private fun restore(snapshot: DirSnapshot) {
        // Drop the listing/reads still running for the folder we're leaving.
        stopBackgroundWork()
        loading.visibility = View.GONE
        path = snapshot.path
        // Re-sort in memory so the global sort setting still applies to the restored folder.
        entries = snapshot.entries.sortedWith(sort.comparator())
        loaded = true
        render()
        val index = snapshot.focusName
            ?.let { name -> entries.indexOfFirst { it.name == name } }
            ?: snapshot.focusIndex
        list.focusRow(index.coerceAtLeast(0))
    }

    private fun newThumbnails(covers: Boolean) =
        ThumbnailLoader(source, covers, File(cacheDir, "thumbnails"))

    /**
     * Warms the covers of the current folder's immediate subfolders (one level only). Only worth
     * doing in grid mode (covers aren't shown in the list) and only once per folder; a short delay
     * means quick navigation never leaves a burst of probes competing with the next folder's listing.
     */
    private fun startCoverPrefetch() {
        if (!folderCovers || !loaded || viewMode != ViewMode.GRID) {
            prefetchJob?.cancel()
            prefetchJob = null
            return
        }
        val target = "$path|$folderCovers"
        // Already queued/running/done for this folder: don't cancel it or start a duplicate.
        if (prefetchedTarget == target) return

        prefetchJob?.cancel()
        prefetchJob = null
        val folders = entries.filter { it.isDir }.map { entry ->
            GridItem(
                path = join(path, entry.name),
                title = entry.name,
                subtitle = null,
                isDir = true,
                isVideo = false,
                isImage = false,
                size = entry.size,
                modified = entry.modified,
            )
        }
        prefetchedTarget = target
        if (folders.isEmpty()) return
        prefetchJob = lifecycleScope.launch {
            delay(PREFETCH_DELAY_MS)
            thumbnails.prefetch(folders, THUMBNAIL_PX)
        }
    }

    private fun render() {
        folderTitle.text = if (path.isEmpty()) source.name else path.substringAfterLast('/')
        crumbs.text = if (path.isEmpty()) {
            "\\\\${source.host}\\${source.share}"
        } else {
            (listOf(source.name) + path.split('/').dropLast(1)).joinToString("  /  ")
        }

        val folders = entries.count { it.isDir }
        val videos = entries.count { it.isVideo }
        val photos = entries.count { it.isImage }
        count.text = listOfNotNull(
            resources.getQuantityString(R.plurals.folder_count, folders, folders).takeIf { folders > 0 },
            resources.getQuantityString(R.plurals.video_count, videos, videos).takeIf { videos > 0 },
            resources.getQuantityString(R.plurals.photo_count, photos, photos).takeIf { photos > 0 },
        ).joinToString("  ·  ")
        sortButton.text = sort.label(this)
        updateViewModeButton()
        empty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE

        val favorites = store.favorites().filter { it.sourceId == source.id }.map { it.path }.toSet()
        val showResume = store.resumeMode() != ResumeMode.RESTART
        val rows = ArrayList<Row>(entries.size)
        val tiles = ArrayList<GridItem>(entries.size)
        for (entry in entries) {
            val full = join(path, entry.name)
            if (entry.isDir) {
                val isFavorite = full in favorites
                val favoriteMarker = if (isFavorite) getString(R.string.favorite_marker) else null
                rows += Row(entry.name, R.drawable.ic_folder, meta = favoriteMarker, chevron = true)
                tiles += GridItem(
                    path = full,
                    title = entry.name,
                    subtitle = favoriteMarker,
                    isDir = true,
                    isVideo = false,
                    isImage = false,
                    size = entry.size,
                    modified = entry.modified,
                )
            } else {
                val resumeMs = if (entry.isVideo && showResume) store.position(smbUri(source.id, full).toString()) else 0L
                // Show the date being sorted by, so the order is easy to follow.
                val date = when (sort.key) {
                    SortKey.NAME -> null
                    SortKey.CREATED -> formatDate(entry.created)
                    SortKey.MODIFIED -> formatDate(entry.modified)
                }
                rows += Row(
                    title = entry.name.substringBeforeLast('.'),
                    icon = if (entry.isVideo) R.drawable.ic_movie else R.drawable.ic_photo,
                    subtitle = listOfNotNull(entry.name.substringAfterLast('.').uppercase(), formatSize(entry.size), date)
                        .joinToString("  ·  "),
                    meta = if (resumeMs > 0) getString(R.string.resume_marker, formatClock(resumeMs)) else null,
                )
                tiles += GridItem(
                    path = full,
                    title = entry.name.substringBeforeLast('.'),
                    subtitle = listOfNotNull(entry.name.substringAfterLast('.').uppercase(), formatSize(entry.size))
                        .joinToString("  ·  "),
                    isDir = false,
                    isVideo = entry.isVideo,
                    isImage = entry.isImage,
                    size = entry.size,
                    modified = entry.modified,
                )
            }
        }
        listAdapter.submit(rows)
        gridAdapter.submit(tiles)
    }

    private fun applyLayoutManager(mode: ViewMode) {
        if (mode == ViewMode.GRID) {
            list.layoutManager = GridLayoutManager(this, gridColumns())
            list.adapter = gridAdapter
        } else {
            list.layoutManager = LinearLayoutManager(this)
            list.adapter = listAdapter
        }
        updateViewModeButton()
    }

    private fun setViewMode(mode: ViewMode) {
        if (mode == viewMode) return
        val focused = list.focusedChild?.let { list.getChildAdapterPosition(it) } ?: 0
        viewMode = mode
        store.saveViewMode(mode)
        applyLayoutManager(mode)
        render()
        list.focusRow(focused.coerceIn(0, (entries.size - 1).coerceAtLeast(0)))
        prefetchedTarget = null
        startCoverPrefetch()
    }

    private fun updateViewModeButton() {
        val grid = viewMode == ViewMode.GRID
        viewModeButton.text = getString(if (grid) R.string.list else R.string.grid)
        viewModeButton.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (grid) R.drawable.ic_list else R.drawable.ic_grid, 0, 0, 0,
        )
        viewModeButton.compoundDrawablesRelative.firstOrNull()?.setTint(getColor(R.color.text_secondary))
    }

    private fun gridColumns(): Int {
        val available = resources.displayMetrics.widthPixels - dp(128)
        return (available / dp(200)).coerceIn(3, 8)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun onItemClick(index: Int) {
        val entry = entries.getOrNull(index) ?: return
        if (entry.isDir) {
            load(join(path, entry.name), push = snapshotCurrent())
            return
        }
        // Queue all photos and videos in this folder, in the order shown, so Right / the end of a
        // video moves on to the next item whatever its type.
        val media = entries.filter { it.isMedia }
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_SOURCE, source.id)
                .putStringArrayListExtra(
                    PlayerActivity.EXTRA_PATHS,
                    ArrayList(media.map { join(path, it.name) })
                )
                .putExtra(PlayerActivity.EXTRA_INDEX, media.indexOf(entry))
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) showSortDialog()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showSortDialog() {
        val options = SortKey.entries.flatMap { key -> listOf(Sort(key, false), Sort(key, true)) }
        val labels = options.map { o ->
            val direction = when {
                o.key == SortKey.NAME -> getString(
                    if (o.descending) R.string.sort_direction_name_desc else R.string.sort_direction_name_asc
                )
                else -> getString(
                    if (o.descending) R.string.sort_direction_date_desc else R.string.sort_direction_date_asc
                )
            }
            getString(R.string.sort_option, getString(o.key.labelRes), direction)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.sort_by)
            .setSingleChoiceItems(labels.toTypedArray(), options.indexOf(sort)) { dialog, which ->
                dialog.dismiss()
                applySort(options[which])
            }
            .show()
    }

    private fun applySort(newSort: Sort) {
        if (newSort == sort) return
        sort = newSort
        store.saveSort(newSort)
        val focused = list.focusedChild?.let { entries.getOrNull(list.getChildAdapterPosition(it)) }
        entries = entries.sortedWith(sort.comparator())
        render()
        list.focusRow(entries.indexOf(focused).coerceAtLeast(0))
    }

    /** Holding OK on a folder pins it to (or unpins it from) the start screen. */
    private fun toggleFavorite(index: Int) {
        val entry = entries.getOrNull(index)?.takeIf { it.isDir } ?: return
        val folder = join(path, entry.name)
        val existing = store.favorite(source.id, folder)
        if (existing == null) {
            store.addFavorite(Favorite(sourceId = source.id, path = folder, name = entry.name))
        } else {
            store.removeFavorite(existing.id)
        }
        val message = getString(
            if (existing == null) R.string.added_to_favorites else R.string.removed_from_favorites,
            entry.name,
        )
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        render()
        list.focusRow(index)
    }

    private fun join(dir: String, name: String) = if (dir.isEmpty()) name else "$dir/$name"
}
