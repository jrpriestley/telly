package house.homehub.telly

import android.app.Activity
import android.graphics.Typeface
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** The player screen's views, found once. */
class PlayerViews(activity: Activity) {
    val root: FrameLayout = activity.findViewById(R.id.root)
    val video: SurfaceView = activity.findViewById(R.id.video)
    val card: TestCard = activity.findViewById(R.id.card)
    val buffering: View = activity.findViewById(R.id.buffering)
    val titleLogo: ImageView = activity.findViewById(R.id.title_logo)
    val gBand: FrameLayout = activity.findViewById(R.id.g_band)
    val gBackdrop: BackdropView = activity.findViewById(R.id.g_backdrop)
    val gArt: ImageView = activity.findViewById(R.id.g_art)
    val gDetails: View = activity.findViewById(R.id.g_details)
    val banner: LinearLayout = activity.findViewById(R.id.banner)
    val channel: TextView = activity.findViewById(R.id.channel)
    val live: TextView = activity.findViewById(R.id.live)
    val clock: TextView = activity.findViewById(R.id.clock)
    val title: TextView = activity.findViewById(R.id.title)
    val subtitle: TextView = activity.findViewById(R.id.subtitle)
    val progress: ProgressLine = activity.findViewById(R.id.progress)
    val times: TextView = activity.findViewById(R.id.times)
    val behind: TextView = activity.findViewById(R.id.behind)
    val upNext: LinearLayout = activity.findViewById(R.id.up_next)
    val up0: LinearLayout = activity.findViewById(R.id.up0)
    val up0Art: ImageView = activity.findViewById(R.id.up0_art)
    val up0When: TextView = activity.findViewById(R.id.up0_when)
    val up0Label: TextView = activity.findViewById(R.id.up0_label)
    val up1: LinearLayout = activity.findViewById(R.id.up1)
    val up1Art: ImageView = activity.findViewById(R.id.up1_art)
    val up1When: TextView = activity.findViewById(R.id.up1_when)
    val up1Label: TextView = activity.findViewById(R.id.up1_label)
    val up2: LinearLayout = activity.findViewById(R.id.up2)
    val up2Art: ImageView = activity.findViewById(R.id.up2_art)
    val up2When: TextView = activity.findViewById(R.id.up2_when)
    val up2Label: TextView = activity.findViewById(R.id.up2_label)
    val skipCredits: TextView = activity.findViewById(R.id.skip_credits)
    val gSearch: SearchBox = activity.findViewById(R.id.g_search)
    val actions: LinearLayout = activity.findViewById(R.id.actions)
    val startOver: TextView = activity.findViewById(R.id.start_over)
    val goLive: TextView = activity.findViewById(R.id.go_live)
    val skip: TextView = activity.findViewById(R.id.skip)
    val like: TextView = activity.findViewById(R.id.like)
    val about: TextView = activity.findViewById(R.id.about)
    val openGuide: TextView = activity.findViewById(R.id.open_guide)
    val tracks: TextView = activity.findViewById(R.id.tracks)
    val sleep: TextView = activity.findViewById(R.id.sleep)
    val subtitles: androidx.media3.ui.SubtitleView = activity.findViewById(R.id.subtitles)
    val offline: TextView = activity.findViewById(R.id.offline)
    val guide: LinearLayout = activity.findViewById(R.id.guide)
    val grid: GuideView = activity.findViewById(R.id.grid)
    val libraryHost: FrameLayout = activity.findViewById(R.id.library_host)
    val settings: SettingsView = activity.findViewById(R.id.settings)
    val preview: FrameLayout = activity.findViewById(R.id.preview)
    val previewArt: ImageView = activity.findViewById(R.id.preview_art)
    val previewLegend: TextView = activity.findViewById(R.id.preview_legend)
    val gChannel: TextView = activity.findViewById(R.id.g_channel)
    val gTitle: TextView = activity.findViewById(R.id.g_title)
    val gSubtitle: TextView = activity.findViewById(R.id.g_subtitle)
    val gWhen: TextView = activity.findViewById(R.id.g_when)
    val gAbout: TextView = activity.findViewById(R.id.g_about)

    fun showChannel(ch: Channel) {
        channel.text = "${ch.number}   ${ch.name}"
    }

    fun useFonts(regular: Typeface, bold: Typeface) {
        card.setFonts(regular, bold)
        for (t in listOf(clock, subtitle, times, behind, up1When, up1Label, up2When, up2Label,
            startOver, goLive, skip, like, about, openGuide, gSubtitle, gWhen, gAbout, gSearch)) {
            t.typeface = regular
        }
        for (t in listOf(channel, title, live, gChannel, gTitle, skipCredits)) t.typeface = bold
    }
}
