package com.example.smbtv

import android.app.Activity
import android.graphics.Typeface
import android.media.ExifInterface
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** What was learned while loading one photo; shown by [PhotoInfoPanel]. */
class PhotoDetails(
    val path: String,
    val bytes: Long,
    val mimeType: String?,
    val width: Int,
    val height: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val sample: Int,
    val embeddedPreview: Boolean,
    val readMs: Long,
    val decodeMs: Long,
    val exif: ExifInterface?,
)

/** Side panel with file, camera, exposure, location and raw EXIF details for the photo on screen. */
class PhotoInfoPanel(private val activity: Activity, private val panel: View, private val scope: CoroutineScope) {

    private val scroll: ScrollView = panel.findViewById(R.id.photo_info_scroll)
    private val table: LinearLayout = panel.findViewById(R.id.photo_info_table)

    val isShowing get() = panel.visibility == View.VISIBLE

    /** GPS position of the photo shown in the panel, if it has one; OK opens it on the map. */
    var location: Pair<Double, Double>? = null
        private set

    /** Bumped on every bind so a slow place lookup can't land on the next photo's panel. */
    private var generation = 0

    fun show() {
        panel.animate().cancel()
        panel.alpha = 0f
        panel.visibility = View.VISIBLE
        panel.animate().alpha(1f).setDuration(180).start()
    }

    fun hide() {
        panel.animate().alpha(0f).setDuration(180).withEndAction { panel.visibility = View.GONE }.start()
    }

    /** Scrolls the panel by roughly a third of a screen; [direction] is -1 (up) or 1 (down). */
    fun scrollBy(direction: Int) = scroll.smoothScrollBy(0, direction * dp(220))

    /** Shows [details], or a loading line for [path] while the photo is still on its way. */
    fun bind(path: String, position: String, details: PhotoDetails?) {
        table.removeAllViews()
        scroll.scrollTo(0, 0)
        location = null
        val bound = ++generation

        section(R.string.photo_section_file)
        row(R.string.photo_name, path.substringAfterLast('/'))
        row(R.string.photo_folder, path.substringBeforeLast('/', "").ifEmpty { "/" })
        row(R.string.photo_position, position)
        if (details == null) {
            row(R.string.photo_status, str(R.string.photo_loading))
            return
        }
        row(R.string.photo_size, formatSize(details.bytes))
        row(
            R.string.photo_format,
            listOfNotNull(path.substringAfterLast('.').uppercase(), details.mimeType).joinToString("  ·  "),
        )

        val exif = details.exif
        section(R.string.photo_section_image)
        val fullW = exif?.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0)?.takeIf { it > 0 }
            ?: exif?.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)?.takeIf { it > 0 && !details.embeddedPreview }
            ?: details.width
        val fullH = exif?.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0)?.takeIf { it > 0 }
            ?: exif?.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)?.takeIf { it > 0 && !details.embeddedPreview }
            ?: details.height
        row(R.string.photo_resolution, "$fullW × $fullH  (%.1f MP)".format(fullW * fullH / 1e6))
        if (details.embeddedPreview) {
            row(R.string.photo_shown, str(R.string.photo_embedded_preview, details.width, details.height))
        }
        row(
            R.string.photo_on_screen,
            "${details.displayWidth} × ${details.displayHeight}" + if (details.sample > 1) "  (1/${details.sample})" else "",
        )
        row(
            R.string.photo_orientation,
            orientationName(exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) ?: 0)?.let { str(it) },
        )
        row(R.string.photo_color_space, when (exif?.getAttributeInt(ExifInterface.TAG_COLOR_SPACE, 0)) {
            1 -> "sRGB"
            65535 -> str(R.string.photo_uncalibrated)
            else -> null
        })

        if (exif != null) {
            section(R.string.photo_section_camera)
            row(
                R.string.photo_camera,
                listOfNotNull(exif.text(ExifInterface.TAG_MAKE), exif.text(ExifInterface.TAG_MODEL))
                    .distinct().joinToString(" ").ifEmpty { null },
            )
            row(
                R.string.photo_lens,
                listOfNotNull(exif.text(TAG_LENS_MAKE), exif.text(TAG_LENS_MODEL)).joinToString(" ").ifEmpty { null },
            )
            row(
                R.string.photo_taken,
                exifDate(
                    exif.text(ExifInterface.TAG_DATETIME_ORIGINAL) ?: exif.text(ExifInterface.TAG_DATETIME),
                    exif.text(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
                ),
            )
            row(R.string.photo_software, exif.text(ExifInterface.TAG_SOFTWARE))
            row(R.string.photo_artist, exif.text(ExifInterface.TAG_ARTIST))

            section(R.string.photo_section_exposure)
            row(R.string.photo_shutter, exif.number(ExifInterface.TAG_EXPOSURE_TIME)?.takeIf { it > 0 }?.let(::shutter))
            row(R.string.photo_aperture, exif.number(ExifInterface.TAG_F_NUMBER)?.takeIf { it > 0 }?.let { "f/%.1f".format(it) })
            row(R.string.photo_iso, exif.text(TAG_PHOTOGRAPHIC_SENSITIVITY) ?: exif.text(ExifInterface.TAG_ISO_SPEED_RATINGS))
            row(R.string.photo_focal_length, exif.number(ExifInterface.TAG_FOCAL_LENGTH)?.takeIf { it > 0 }?.let { mm ->
                val eq = exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0)
                if (eq > 0) str(R.string.photo_mm_equiv, mm, eq) else "%.1f mm".format(mm)
            })
            row(R.string.photo_exposure_bias, exif.number(ExifInterface.TAG_EXPOSURE_BIAS_VALUE)?.let { "%+.1f EV".format(it) })
            row(R.string.photo_program, programName(exif.getAttributeInt(ExifInterface.TAG_EXPOSURE_PROGRAM, -1))?.let { str(it) })
            row(R.string.photo_metering, meteringName(exif.getAttributeInt(ExifInterface.TAG_METERING_MODE, -1))?.let { str(it) })
            row(
                R.string.photo_flash,
                exif.text(ExifInterface.TAG_FLASH)?.toIntOrNull()?.let {
                    str(if (it and 1 == 1) R.string.photo_flash_fired else R.string.photo_flash_off)
                },
            )
            row(R.string.photo_white_balance, when (exif.getAttributeInt(ExifInterface.TAG_WHITE_BALANCE, -1)) {
                0 -> str(R.string.photo_auto)
                1 -> str(R.string.photo_manual)
                else -> null
            })

            val latLong = FloatArray(2)
            if (exif.getLatLong(latLong)) {
                val lat = latLong[0].toDouble()
                val lon = latLong[1].toDouble()
                location = lat to lon
                section(R.string.photo_section_location)
                val place = row(R.string.photo_place, str(R.string.photo_locating))
                scope.launch {
                    val name = Places.lookup(activity, lat, lon)
                    if (bound == generation) place?.text = name ?: str(R.string.photo_unknown)
                }
                row(R.string.photo_coordinates, "%.6f, %.6f".format(Locale.US, lat, lon))
                    ?.setTextColor(activity.getColor(R.color.accent))
                row(R.string.photo_map, str(R.string.photo_press_ok_map))
                    ?.setTextColor(activity.getColor(R.color.accent))
                exif.getAltitude(Double.NaN).takeIf { !it.isNaN() }?.let {
                    row(R.string.photo_altitude, "%.0f m".format(it))
                }
                row(
                    R.string.photo_gps_time,
                    listOfNotNull(
                        exif.text(ExifInterface.TAG_GPS_DATESTAMP),
                        exif.text(ExifInterface.TAG_GPS_TIMESTAMP),
                    ).joinToString(" ").ifEmpty { null },
                )
            }
        }

        section(R.string.photo_section_loading)
        row(
            R.string.photo_read,
            "${details.readMs} ms" + if (details.readMs > 0) {
                "  (%.1f MB/s)".format(details.bytes / 1e3 / details.readMs)
            } else "",
        )
        row(R.string.photo_decode, "${details.decodeMs} ms")

        val all = exif?.let(::allTags).orEmpty()
        if (all.isNotEmpty()) {
            section(R.string.photo_all_tags, all.size)
            all.forEach { (tag, value) -> row(tag, value) }
        }
    }

    private fun str(@StringRes id: Int, vararg args: Any): String = activity.getString(id, *args)

    private fun section(@StringRes title: Int, vararg args: Any) {
        table.addView(TextView(activity).apply {
            text = activity.getString(title, *args).uppercase()
            letterSpacing = 0.18f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(0xFF8A94A3.toInt())
            setPadding(0, if (table.childCount == 0) 0 else dp(12), 0, dp(3))
        })
    }

    private fun row(@StringRes label: Int, value: String?): TextView? = row(activity.getString(label), value)

    /** Adds a label/value row and returns its value view; rows without a value are skipped to keep the panel short. */
    private fun row(label: String, value: String?): TextView? {
        if (value.isNullOrBlank()) return null
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(TextView(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(0xFF8A94A3.toInt())
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(dp(150), LinearLayout.LayoutParams.WRAP_CONTENT))
        val valueView = TextView(activity).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(0xFFFFFFFF.toInt())
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = "tnum"
        }
        row.addView(valueView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.setPadding(0, dp(1), 0, dp(1))
        table.addView(row)
        return valueView
    }

    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).roundToInt()

    private companion object {
        // Read by the platform ExifInterface but not exposed as constants there.
        const val TAG_LENS_MAKE = "LensMake"
        const val TAG_LENS_MODEL = "LensModel"
        const val TAG_PHOTOGRAPHIC_SENSITIVITY = "PhotographicSensitivity"

        /** Every TAG_* constant ExifInterface knows (found once by reflection), plus the hidden ones above. */
        val TAGS: List<String> by lazy {
            ExifInterface::class.java.fields
                .filter { it.name.startsWith("TAG_") && it.type == String::class.java }
                .mapNotNull { runCatching { it.get(null) as String }.getOrNull() }
                .plus(listOf(TAG_LENS_MAKE, TAG_LENS_MODEL, TAG_PHOTOGRAPHIC_SENSITIVITY))
                .distinct()
                .sorted()
        }

        /** Binary blobs that are useless (and huge) as text. */
        val SKIPPED = setOf("MakerNote", "UserComment", "JPEGInterchangeFormat", "JPEGInterchangeFormatLength", "StripOffsets", "StripByteCounts", "XMP")

        fun allTags(exif: ExifInterface): List<Pair<String, String>> =
            TAGS.filter { it !in SKIPPED }
                .mapNotNull { tag -> exif.getAttribute(tag)?.trim()?.takeIf { it.isNotEmpty() }?.let { tag to it.take(120) } }

        fun ExifInterface.text(tag: String) = getAttribute(tag)?.trim()?.takeIf { it.isNotEmpty() }

        fun ExifInterface.number(tag: String) = getAttributeDouble(tag, Double.NaN).takeUnless { it.isNaN() }

        fun shutter(seconds: Double) =
            if (seconds >= 0.5) "%.1f s".format(seconds).replace(".0 s", " s") else "1/${(1 / seconds).roundToInt()} s"

        fun exifDate(value: String?, offset: String?): String? {
            value ?: return null
            val date = runCatching { SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(value) }.getOrNull() ?: return value
            return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(date) + (offset?.let { "  (UTC$it)" } ?: "")
        }

        @StringRes
        fun orientationName(o: Int) = when (o) {
            ExifInterface.ORIENTATION_NORMAL -> R.string.orient_normal
            ExifInterface.ORIENTATION_ROTATE_90 -> R.string.orient_rotated_90
            ExifInterface.ORIENTATION_ROTATE_180 -> R.string.orient_rotated_180
            ExifInterface.ORIENTATION_ROTATE_270 -> R.string.orient_rotated_270
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> R.string.orient_mirrored
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> R.string.orient_flipped
            ExifInterface.ORIENTATION_TRANSPOSE -> R.string.orient_transposed
            ExifInterface.ORIENTATION_TRANSVERSE -> R.string.orient_transversed
            else -> null
        }

        @StringRes
        fun programName(p: Int) = when (p) {
            1 -> R.string.program_manual
            2 -> R.string.program_auto
            3 -> R.string.program_aperture
            4 -> R.string.program_shutter
            5 -> R.string.program_creative
            6 -> R.string.program_action
            7 -> R.string.program_portrait
            8 -> R.string.program_landscape
            else -> null
        }

        @StringRes
        fun meteringName(m: Int) = when (m) {
            1 -> R.string.meter_average
            2 -> R.string.meter_center
            3 -> R.string.meter_spot
            4 -> R.string.meter_multi_spot
            5 -> R.string.meter_pattern
            6 -> R.string.meter_partial
            else -> null
        }
    }
}
