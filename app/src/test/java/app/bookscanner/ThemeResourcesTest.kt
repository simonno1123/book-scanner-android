package app.bookscanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * V-18：主题跟随系统深浅色。资源文件无法在 JVM 上渲染，这里检查约定：
 * 浅色 / 深色各有定义、深色与旧版一致、拍摄界面顶栏底栏固定深色、浅色强调色对比度足够。
 */
class ThemeResourcesTest {

    private val res = File("src/main/res")

    private fun styles(dir: String): Map<String, Element> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(res, "$dir/themes.xml"))
        val list = doc.getElementsByTagName("style")
        return (0 until list.length).map { list.item(it) as Element }.associateBy { it.getAttribute("name") }
    }

    private fun items(style: Element): Map<String, String> {
        val list = style.getElementsByTagName("item")
        return (0 until list.length).map { list.item(it) as Element }
            .associate { it.getAttribute("name") to it.textContent.trim() }
    }

    @Test fun lightAndDarkBaseThemesBothExist() {
        val light = styles("values")["Base.Theme.BookScanner"]
        val dark = styles("values-night")["Base.Theme.BookScanner"]
        assertNotNull(light)
        assertNotNull(dark)
        assertTrue(light!!.getAttribute("parent").contains("Light"))
        assertTrue(dark!!.getAttribute("parent").contains("Dark"))
        assertEquals("Base.Theme.BookScanner", styles("values")["Theme.BookScanner"]!!.getAttribute("parent"))
        assertEquals("Base.Theme.BookScanner", styles("values-v27")["Theme.BookScanner"]!!.getAttribute("parent"))
    }

    @Test fun darkThemeKeepsPreviousLook() {
        val dark = items(styles("values-night")["Base.Theme.BookScanner"]!!)
        assertEquals("#F2B134", dark["colorPrimary"])
        assertEquals("#1A1A1A", dark["colorOnPrimary"])
        assertEquals("#000000", dark["android:windowBackground"])
    }

    @Test fun lightThemeKeepsCameraBackgroundAndLightSystemBarIcons() {
        val light = items(styles("values")["Base.Theme.BookScanner"]!!)
        assertEquals("#000000", light["android:windowBackground"])
        assertEquals("false", light["android:windowLightStatusBar"])
        assertEquals("false", items(styles("values-v27")["Theme.BookScanner"]!!)["android:windowLightNavigationBar"])
    }

    @Test fun lightAccentIsReadableOnWhite() {
        val light = items(styles("values")["Base.Theme.BookScanner"]!!)
        val ratio = contrast(light["colorPrimary"]!!, "#FFFFFF")
        assertTrue("对比度 $ratio 不足 4.5", ratio >= 4.5)
        assertTrue(contrast(light["colorPrimary"]!!, light["colorOnPrimary"]!!) >= 4.5)
    }

    @Test fun cameraBarsStayDarkInBothModes() {
        val overlay = styles("values")["ThemeOverlay.BookScanner.Camera"]
        assertNotNull(overlay)
        assertTrue(overlay!!.getAttribute("parent").contains("Dark"))
        assertEquals("#F2B134", items(overlay)["colorPrimary"])

        val layout = File(res, "layout/activity_main.xml").readText()
        for (id in listOf("topBar", "bottomPanel")) {
            val start = layout.indexOf("android:id=\"@+id/$id\"")
            assertTrue(start >= 0)
            val tagEnd = layout.indexOf('>', start)
            assertTrue(
                "$id 应使用拍摄界面深色主题",
                layout.substring(start, tagEnd).contains("android:theme=\"@style/ThemeOverlay.BookScanner.Camera\"")
            )
        }
    }

    @Test fun settingsDialogHasNoFixedTextColors() {
        // 设置对话框跟随系统主题，不能写死文字颜色，否则浅色下看不清
        val xml = File(res, "layout/dialog_settings.xml").readText()
        assertTrue(!xml.contains("textColor") && !xml.contains("android:background=\"#"))
    }

    private fun contrast(a: String, b: String): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun luminance(hex: String): Double {
        val v = hex.removePrefix("#").takeLast(6).toInt(16)
        val ch = listOf((v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF).map {
            val c = it / 255.0
            if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch[0] + 0.7152 * ch[1] + 0.0722 * ch[2]
    }
}
