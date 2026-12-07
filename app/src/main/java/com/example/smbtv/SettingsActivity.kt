package com.example.smbtv

import android.app.AlertDialog
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** App-wide playback and display preferences. Each row opens a single-choice list. */
class SettingsActivity : ComponentActivity() {

    private lateinit var store: Store
    private lateinit var list: RecyclerView
    private val adapter = RowAdapter(onClick = ::onRowClick)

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
                Row("Resume playback", R.drawable.ic_play, subtitle = store.resumeMode().label, chevron = true),
                Row(
                    "Autoplay next item",
                    R.drawable.ic_skip_next,
                    subtitle = if (store.autoPlayNext()) "On" else "Off",
                    chevron = true,
                ),
                Row(
                    "Seek step (Left / Right)",
                    R.drawable.ic_forward,
                    subtitle = "${store.seekStepMs() / 1000} seconds",
                    chevron = true,
                ),
                Row("Network buffer", R.drawable.ic_server, subtitle = store.bufferProfile().label, chevron = true),
                Row(
                    "Folder covers",
                    R.drawable.ic_folder,
                    subtitle = if (store.folderCovers()) "On (use folder.jpg)" else "Off (plain folder icon)",
                    chevron = true,
                ),
            )
        )
    }

    private fun onRowClick(index: Int) {
        when (index) {
            0 -> choose(
                "Resume playback",
                ResumeMode.entries.map { it.label },
                store.resumeMode().ordinal,
                index,
            ) { store.saveResumeMode(ResumeMode.entries[it]) }

            1 -> choose(
                "Autoplay next item",
                listOf("On", "Off"),
                if (store.autoPlayNext()) 0 else 1,
                index,
            ) { store.saveAutoPlayNext(it == 0) }

            2 -> {
                val steps = listOf(5_000L, 10_000L, 30_000L)
                choose(
                    "Seek step (Left / Right)",
                    steps.map { "${it / 1000} seconds" },
                    steps.indexOf(store.seekStepMs()).coerceAtLeast(0),
                    index,
                ) { store.saveSeekStepMs(steps[it]) }
            }

            3 -> choose(
                "Network buffer",
                BufferProfile.entries.map { "${it.label}  (${it.readAheadBytes / (1024 * 1024)} MB × ${it.parallelReads})" },
                store.bufferProfile().ordinal,
                index,
            ) { store.saveBufferProfile(BufferProfile.entries[it]) }

            4 -> choose(
                "Folder covers",
                listOf("Off (plain folder icon)", "On (use folder.jpg)"),
                if (store.folderCovers()) 1 else 0,
                index,
            ) { store.saveFolderCovers(it == 1) }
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
