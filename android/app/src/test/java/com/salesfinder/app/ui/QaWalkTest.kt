package com.salesfinder.app.ui

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.salesfinder.app.MainActivity
import androidx.compose.ui.semantics.getOrNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Walks the real app against a running server (-Psalesfinder.server=http://127.0.0.1:PORT -Pqa.server=1 -Pqa.shots=dir); excluded in build.gradle.kts otherwise. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "iw-w411dp-h914dp-420dpi")
@OptIn(ExperimentalTestApi::class)
class QaWalkTest {
    // Before the activity starts: the app's own initializer doesn't run under Robolectric
    @get:Rule(order = 0) val work = object : org.junit.rules.ExternalResource() {
        override fun before() {
            val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            if (!androidx.work.WorkManager.isInitialized()) androidx.work.WorkManager.initialize(ctx, androidx.work.Configuration.Builder().build())
        }
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private fun shot(name: String) {
        val v = ui.activity.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { v.draw(android.graphics.Canvas(b)) }
        File(System.getProperty("qa.shots")!!, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }
    private fun waitText(t: String, sub: Boolean = true, ms: Long = 40_000) = ui.waitUntilAtLeastOneExists(hasText(t, substring = sub), ms)
    private fun dump(tag: String) {
        val out = StringBuilder()
        fun rec(n: androidx.compose.ui.semantics.SemanticsNode) {
            n.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.let { out.append(it.joinToString(" / ") { a -> a.text }).append('\n') }
            n.children.forEach(::rec)
        }
        ui.onAllNodes(isRoot()).fetchSemanticsNodes().forEach(::rec)
        File(System.getProperty("qa.shots")!!, "$tag.txt").writeText(out.toString())
    }
    private fun see(tag: String) { ui.waitForIdle(); dump(tag); shot(tag) }

    @Test fun home() {
        waitText("כמה עולה"); waitText("כדאי להצטייד"); see("home")
    }

    private fun tab(t: String) { waitText(t, false); ui.onNode(hasText(t) and hasClickAction()).performClick() }
    private fun scrollTo(t: String) { ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText(t, substring = true)); ui.waitForIdle() }

    @Test fun listAndPlan() {
        tab("רשימה"); waitText("בורגול"); Thread.sleep(3000); ui.mainClock.advanceTimeBy(1500); Thread.sleep(3000); ui.waitForIdle()
        scrollTo("כמה תעלה הרשימה בכל חנות"); see("list_card")
        ui.onNodeWithText("כמה תעלה הרשימה בכל חנות").performClick()
        waitText("הכי זול ב"); see("plan1")
        ui.onNodeWithText("השוואה בין החנויות").performClick(); see("plan1open"); ui.onNodeWithText("השוואה בין החנויות").performClick()
        scrollTo("קפה"); see("plan2")
        scrollTo("בורגול"); ui.onAllNodesWithContentDescription("בכל החנויות", substring = true).onFirst().performClick(); see("plan3")
    }

    @Test fun listEditing() {
        tab("רשימה"); waitText("בורגול")
        ui.onNode(hasSetTextAction()).performTextInput("4 בדיקת מסך"); ui.onNode(hasSetTextAction()).performImeAction()
        waitText("בדיקת מסך"); scrollTo("בדיקת מסך"); see("edit_added")
    }

    @Test fun storePage() {
        waitText("כדאי להצטייד"); ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText("חביב", substring = true) and hasClickAction())
        see("home_stores"); ui.onAllNodes(hasText("חביב", substring = true) and hasClickAction()).onLast().performClick()
        waitText("זול כאן", true); Thread.sleep(3000); see("store_yours")
        ui.onAllNodes(hasText("זול כאן") and hasClickAction()).onFirst().performClick(); Thread.sleep(3500); see("store_value")
    }

    @Test fun hiding() {
        waitText("כדאי להצטייד"); see("hide_0home")
        waitText("לכל", true); ui.onAllNodes(hasText("לכל", substring = true)).onFirst().performScrollTo().performClick()
        waitText("זולים ב-30%"); waitText("מוצרים שלכם"); see("hide_1stock")
        ui.onAllNodesWithContentDescription("לא מעניין, להסתיר").onFirst().performClick()
        waitText("להסתיר גם דומים"); see("hide_2row")
        ui.onNodeWithText("ביטול").performClick(); ui.waitUntilDoesNotExist(hasText("הוסתר", substring = true), 10_000)
        ui.onNodeWithContentDescription("מוצרים מוסתרים").performClick()
        waitText("בדיקה"); ui.onNode(hasSetTextAction()).performTextInput("שוקולד"); ui.onNodeWithText("בדיקה").performClick()
        waitText(" מוצרים:"); see("hide_3word")
        val dialog = (ui.onNode(isDialog()).fetchSemanticsNode().root as androidx.compose.ui.platform.ViewRootForTest).view.rootView
        val b = Bitmap.createBitmap(dialog.width, dialog.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { dialog.draw(android.graphics.Canvas(b)) }
        File(System.getProperty("qa.shots")!!, "hide_3dialog.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) }
        ui.onNodeWithText("הסתרה").performClick()
        waitText("כל מוצר עם: שוקולד"); see("hide_4list")
    }

    @Test fun productPage() {
        waitText("פמפרס"); ui.onAllNodes(hasText("פמפרס", substring = true)).onFirst().performClick()
        waitText("הכי זול"); Thread.sleep(1000); see("product")
        tab("בית"); waitText("מה משתלם היום"); see("product_home")      // the tab it was opened from leads back to its start
    }

    @Test fun notFound() {
        waitText("כמה עולה"); ui.onAllNodesWithContentDescription("ברקוד", substring = true).onFirst().performClick()
        ui.onNode(hasSetTextAction()).performTextInput("7290000000008"); ui.onNode(hasSetTextAction()).performImeAction()
        waitText("סריקה נוספת"); see("not_found")
    }

    @Test fun receipts() {
        tab("הקניות שלנו"); waitText("קבלות (", true); ui.onAllNodes(hasText("קבלות (", substring = true)).onFirst().performClick()
        waitText("סופר ברקת"); see("receipts"); ui.onAllNodes(hasText("סופר ברקת", substring = true)).onFirst().performClick()
        waitText("₪", true); ui.waitUntilAtLeastOneExists(hasText("סה\"כ", substring = true), 20_000); see("receipt")
    }

    @Test fun offline() {
        assumeTrue(System.getProperty("qa.server") == "off")
        waitText("אין חיבור"); see("off_home"); tab("רשימה"); waitText("אין חיבור"); see("off_list")
    }

    @Test fun settings() {
        ui.onNodeWithContentDescription("הגדרות").performClick(); Thread.sleep(3000); see("settings")
    }

    @Test fun mine() {
        waitText("הקניות שלנו", false); ui.onNode(hasText("הקניות שלנו") and hasClickAction()).performClick()
        waitText("צילום קבלה"); Thread.sleep(3000); see("mine")
    }

    @Test @Config(qualifiers = "iw-w320dp-h568dp-320dpi", fontScale = 1.5f)
    fun smallPhoneBigText() {
        waitText("כדאי להצטייד"); see("small_home"); tab("רשימה"); waitText("בורגול"); Thread.sleep(4000); ui.mainClock.advanceTimeBy(1500); Thread.sleep(3000); ui.waitForIdle()
        scrollTo("כמה תעלה הרשימה בכל חנות"); see("small_card"); ui.onNodeWithText("כמה תעלה הרשימה בכל חנות").performScrollTo().performClick(); waitText("השוואה בין"); see("small_plan")
    }

    @Test fun search() {
        waitText("כמה עולה"); ui.onAllNodes(hasText("כמה עולה", substring = true)).onFirst().performClick()
        ui.waitUntilAtLeastOneExists(hasSetTextAction(), 10_000)
        ui.onNode(hasSetTextAction()).performTextInput("ניר טואלט"); waitText("נייר טואלט"); see("search")
        ui.onNode(hasSetTextAction()).performTextReplacement("בלהבלה"); Thread.sleep(2500); see("search_none")
    }

    @Test fun stockUp() {
        waitText("לכל", true); ui.onAllNodes(hasText("לכל", substring = true)).onFirst().performScrollTo().performClick()
        waitText("זולים ב-30%"); Thread.sleep(3000); see("stockup")
    }
}
