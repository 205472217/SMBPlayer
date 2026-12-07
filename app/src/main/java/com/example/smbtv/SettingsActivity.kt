package com.example.smbtv

import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** App-wide playback and display preferences. Each row opens a single-choice list. */
class SettingsActivity : ComponentActivity() {

    private lateinit var store: Store
    private lateinit var list: RecyclerView
    private val adapter = RowAdapter(onClick = ::onRowClick)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        store = Store(this)
        list = findViewById(R.id.settings_list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        render()
        list.focusRow(0)
    }

    private fun render() {
        adapter.submit(
            listOf(
                Row(
                    getString(R.string.settings_resume_playback),
                    R.drawable.ic_play,
                    subtitle = store.resumeMode().label(this),
                    chevron = true,
                ),
                Row(
                    getString(R.string.settings_autoplay_next),
                    R.drawable.ic_skip_next,
                    subtitle = getString(if (store.autoPlayNext()) R.string.on else R.string.off),
                    chevron = true,
                ),
                Row(
                    getString(R.string.settings_seek_step),
                    R.drawable.ic_forward,
                    subtitle = getString(R.string.seconds_count, (store.seekStepMs() / 1000).toInt()),
                    chevron = true,
                ),
                Row(
                    getString(R.string.settings_network_buffer),
                    R.drawable.ic_server,
                    subtitle = store.bufferProfile().label(this),
                    chevron = true,
                ),
                Row(
                    getString(R.string.settings_folder_covers),
                    R.drawable.ic_folder,
                    subtitle = getString(
                        if (store.folderCovers()) R.string.folder_covers_on else R.string.folder_covers_off
                    ),
                    chevron = true,
                ),
                Row(
                    getString(R.string.settings_language),
                    R.drawable.ic_info,
                    subtitle = if (AppLocale.current(this) == AppLocale.CHINESE) {
                        getString(R.string.language_chinese)
                    } else {
                        getString(R.string.language_english)
                    },
                    chevron = true,
                ),
            )
        )
    }

    private fun onRowClick(index: Int) {
        when (index) {
            0 -> choose(
                getString(R.string.settings_resume_playback),
                ResumeMode.entries.map { it.label(this) },
                store.resumeMode().ordinal,
                index,
            ) { store.saveResumeMode(ResumeMode.entries[it]) }

            1 -> choose(
                getString(R.string.settings_autoplay_next),
                listOf(getString(R.string.on), getString(R.string.off)),
                if (store.autoPlayNext()) 0 else 1,
                index,
            ) { store.saveAutoPlayNext(it == 0) }

            2 -> {
                val steps = listOf(5_000L, 10_000L, 30_000L)
                choose(
                    getString(R.string.settings_seek_step),
                    steps.map { getString(R.string.seconds_count, (it / 1000).toInt()) },
                    steps.indexOf(store.seekStepMs()).coerceAtLeast(0),
                    index,
                ) { store.saveSeekStepMs(steps[it]) }
            }

            3 -> choose(
                getString(R.string.settings_network_buffer),
                BufferProfile.entries.map {
                    val mb = it.readAheadBytes / (1024 * 1024)
                    getString(R.string.buffer_option, it.label(this), mb, it.parallelReads)
                },
                store.bufferProfile().ordinal,
                index,
            ) { store.saveBufferProfile(BufferProfile.entries[it]) }

            4 -> choose(
                getString(R.string.settings_folder_covers),
                listOf(getString(R.string.folder_covers_off), getString(R.string.folder_covers_on)),
                if (store.folderCovers()) 1 else 0,
                index,
            ) { store.saveFolderCovers(it == 1) }

            5 -> choose(
                getString(R.string.settings_language),
                listOf(getString(R.string.language_english), getString(R.string.language_chinese)),
                if (AppLocale.current(this) == AppLocale.CHINESE) 1 else 0,
                index,
            ) {
                AppLocale.save(this, if (it == 1) AppLocale.CHINESE else AppLocale.ENGLISH)
                recreate()
            }
        }
    }

    private fun choose(title: String, labels: List<String>, selected: Int, index: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, which ->
                dialog.dismiss()
                onPick(which)
                render()
                list.focusRow(index)
            }
            .show()
    }
}
