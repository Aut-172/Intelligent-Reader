package reader.androidapp

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderNavigationDeviceTest {
    @Test fun shelfReadingAndSearchRemainReachableWithoutDocuments() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as MainActivity
        try {
            val root = (activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout)
            val tabs = root.getChildAt(1) as LinearLayout
            val shelf = tabs.getChildAt(0) as Button
            val reading = tabs.getChildAt(1) as Button
            val search = tabs.getChildAt(2) as Button
            assertTrue(shelf.isSelected)
            assertTrue(findText(root, "我的书架")?.isShown == true)

            instrumentation.runOnMainSync { search.performClick() }
            assertTrue(search.isSelected)
            assertTrue(findText(root, "查找阅读线索")?.isShown == true)
            assertFalse(findText(root, "我的书架")?.isShown == true)

            instrumentation.runOnMainSync { reading.performClick() }
            assertTrue(reading.isSelected)
            assertTrue(findText(root, "阅读 · 从书架选择文档")?.isShown == true)
            assertTrue(findText(root, "选择段落查看完整内容并添加笔记")?.isShown == true)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun findText(view: View, text: String): TextView? {
        if (view is TextView && view.text.toString() == text) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findText(view.getChildAt(index), text)?.let { return it }
        }
        return null
    }
}
