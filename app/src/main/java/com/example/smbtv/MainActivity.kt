package com.example.smbtv

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.UUID

class MainActivity : ComponentActivity() {

    /** What each row on the start screen stands for. */
    private sealed interface Item {
        data class Header(val title: String) : Item
        data class Fav(val favorite: Favorite, val source: SmbSource) : Item
        data class Share(val source: SmbSource) : Item
        data object Add : Item
    }

    private lateinit var store: Store
    private lateinit var list: RecyclerView
    private lateinit var hint: TextView
    private val adapter = RowAdapter(onClick = ::onRowClick, onLongClick = ::showOptions)
    private var items: List<Item> = emptyList()

    /** The row being reordered with Up/Down, or null when not in move mode. */
    private var moving: Item? = null

    private var language = ""

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        language = AppLocale.current(this)
        setContentView(R.layout.activity_main)
        store = Store(this)
        list = findViewById(R.id.sources)
        hint = findViewById(R.id.hint)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        findViewById<View>(R.id.settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        if (AppLocale.current(this) != language) {
            recreate()
            return
        }
        // At the home screen nothing should still be reading over SMB; abort anything left over.
        Smb.closeAll()
        reload()
    }

    private fun reload() {
        val sources = store.sources()
        val byId = sources.associateBy { it.id }
        // Favorites whose share was removed are dropped by Store.removeSource; skip any stragglers.
        val favorites = store.favorites().mapNotNull { f -> byId[f.sourceId]?.let { Item.Fav(f, it) } }

        items = buildList {
            if (favorites.isNotEmpty()) {
                add(Item.Header(getString(R.string.favorites)))
                addAll(favorites)
            }
            add(Item.Header(getString(R.string.network_shares)))
            sources.forEach { add(Item.Share(it)) }
            add(Item.Add)
        }
        adapter.submit(items.map(::rowFor))

        hint.text = if (moving != null) {
            getString(R.string.move_mode_hint)
        } else {
            getString(R.string.item_actions_hint)
        }
        hint.visibility = if (sources.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun rowFor(item: Item): Row {
        val meta = if (item == moving) getString(R.string.moving) else null
        return when (item) {
            is Item.Header -> Row(item.title, header = true)
            is Item.Fav -> Row(
                item.favorite.name,
                R.drawable.ic_star,
                subtitle = (listOf(item.source.name) + item.favorite.path.split('/')).joinToString("  /  "),
                meta = meta,
                chevron = meta == null,
            )
            is Item.Share -> Row(
                item.source.name,
                R.drawable.ic_server,
                subtitle = "\\\\${item.source.host}\\${item.source.share}",
                meta = meta,
                chevron = meta == null,
            )
            Item.Add -> Row(
                getString(R.string.add_network_share),
                R.drawable.ic_add,
                subtitle = getString(R.string.add_network_share_subtitle),
            )
        }
    }

    private fun onRowClick(index: Int) {
        when (val item = items.getOrNull(index)) {
            is Item.Fav -> open(item.source, item.favorite.path)
            is Item.Share -> open(item.source, "")
            Item.Add -> showShareDialog(null)
            else -> Unit
        }
    }

    private fun open(source: SmbSource, path: String) {
        startActivity(
            Intent(this, BrowserActivity::class.java)
                .putExtra(BrowserActivity.EXTRA_SOURCE, source.id)
                .putExtra(BrowserActivity.EXTRA_PATH, path)
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val item = moving
        if (item != null) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> move(item, -1)
                    KeyEvent.KEYCODE_DPAD_DOWN -> move(item, 1)
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK -> {
                        moving = null
                        reload()
                        list.focusRow(items.indexOf(item))
                    }
                }
            }
            // Swallow every key in move mode so focus stays on the row being moved.
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_MENU) {
            list.focusedChild?.let { showOptions(list.getChildAdapterPosition(it)) }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun move(item: Item, delta: Int) {
        val moved = when (item) {
            is Item.Fav -> store.moveFavorite(item.favorite.id, delta)
            is Item.Share -> store.moveSource(item.source.id, delta)
            else -> false
        }
        if (moved) {
            reload()
            list.focusRow(items.indexOf(item))
        }
    }

    private fun startMoving(item: Item) {
        moving = item
        reload()
        list.focusRow(items.indexOf(item))
    }

    private fun showOptions(index: Int) {
        when (val item = items.getOrNull(index)) {
            is Item.Fav -> menu(
                item.favorite.name,
                getString(R.string.open) to { open(item.source, item.favorite.path) },
                getString(R.string.rename) to {
                    showRenameDialog(item.favorite.name) { store.renameFavorite(item.favorite.id, it) }
                },
                getString(R.string.move) to { startMoving(item) },
                getString(R.string.remove_from_favorites) to {
                    confirm(getString(R.string.remove_favorite_confirm, item.favorite.name), getString(R.string.remove)) {
                        store.removeFavorite(item.favorite.id)
                    }
                },
            )
            is Item.Share -> menu(
                item.source.name,
                getString(R.string.open) to { open(item.source, "") },
                getString(R.string.rename) to {
                    showRenameDialog(item.source.name) { store.updateSource(item.source.copy(name = it)) }
                },
                getString(R.string.edit_connection) to { showShareDialog(item.source) },
                getString(R.string.move) to { startMoving(item) },
                getString(R.string.remove) to {
                    confirm(
                        getString(R.string.remove_source_confirm, item.source.name),
                        getString(R.string.remove),
                        getString(R.string.remove_source_message),
                    ) {
                        store.removeSource(item.source.id)
                        Smb.closeAll()
                    }
                },
            )
            else -> Unit
        }
    }

    private fun menu(title: String, vararg actions: Pair<String, () -> Unit>) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun confirm(title: String, action: String, message: String? = null, onConfirm: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(action) { _, _ ->
                onConfirm()
                reload()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showRenameDialog(current: String, onRename: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(current)
            setSingleLine(true)
            setSelection(current.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_title)
            .setView(LinearLayout(this).apply {
                setPadding(48, 24, 48, 0)
                addView(input, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    onRename(name)
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Adds a new share, or edits [existing] in place (keeping its id, so favorites and resume points survive). */
    private fun showShareDialog(existing: SmbSource?) {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }

        fun field(hint: String, value: String = "", password: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            setSingleLine(true)
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            form.addView(this)
        }

        val name = field(getString(R.string.field_name_hint), existing?.name.orEmpty())
        val host = field(getString(R.string.field_host_hint), existing?.host.orEmpty())
        val share = field(getString(R.string.field_share_hint), existing?.share.orEmpty())
        val port = field(getString(R.string.field_port_hint), (existing?.port ?: 445).toString())
        val domain = field(getString(R.string.field_domain_hint), existing?.domain.orEmpty())
        val user = field(getString(R.string.field_user_hint), existing?.user.orEmpty())
        val pass = field(getString(R.string.field_password_hint), existing?.password.orEmpty(), password = true)

        AlertDialog.Builder(this)
            .setTitle(
                if (existing == null) getString(R.string.add_smb_share)
                else getString(R.string.edit_share_title, existing.name)
            )
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
            .apply {
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val h = host.text.toString().trim()
                        val s = share.text.toString().trim()
                        if (h.isEmpty() || s.isEmpty()) {
                            Toast.makeText(this@MainActivity, R.string.host_and_share_required, Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        val source = SmbSource(
                            id = existing?.id ?: UUID.randomUUID().toString(),
                            name = name.text.toString().trim().ifEmpty { h },
                            host = h,
                            port = port.text.toString().toIntOrNull() ?: 445,
                            share = s,
                            domain = domain.text.toString().trim(),
                            user = user.text.toString().trim(),
                            password = pass.text.toString(),
                        )
                        if (existing == null) {
                            store.addSource(source)
                        } else {
                            store.updateSource(source)
                            // Drop the old session so the corrected host/share/password is used
                            // immediately instead of retrying the cached (wrong) connection.
                            Smb.closeAll()
                        }
                        reload()
                        dismiss()
                    }
                }
                show()
            }
    }
}
