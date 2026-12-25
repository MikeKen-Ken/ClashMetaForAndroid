package com.github.kr328.clash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LayoutBottomSpacingTest {
    private val androidNs = "http://schemas.android.com/apk/res/android"

    private val repoRoot: File by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "design/src/main/res/layout").isDirectory) {
                return@lazy dir
            }
            dir = dir.parentFile
        }
        error("Cannot locate repo root containing design/src/main/res/layout from ${System.getProperty("user.dir")}")
    }

    private fun parseXml(relativePath: String): Document {
        val file = File(repoRoot, relativePath)
        assertTrue("Missing file: ${file.path}", file.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        return factory.newDocumentBuilder().parse(file)
    }

    private fun readText(relativePath: String): String {
        val file = File(repoRoot, relativePath)
        assertTrue("Missing file: ${file.path}", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    private fun NodeList.elements(): List<Element> = buildList {
        for (i in 0 until length) {
            val node = item(i)
            if (node is Element) add(node)
        }
    }

    private fun Element.androidAttr(name: String): String? =
        getAttributeNS(androidNs, name).takeIf { it.isNotEmpty() }

    private fun findById(doc: Document, id: String): Element? {
        val all = doc.getElementsByTagName("*").elements()
        return all.firstOrNull {
            val raw = it.androidAttr("id") ?: return@firstOrNull false
            raw == "@+id/$id" || raw == "@id/$id"
        }
    }

    private fun hasVerticalItemPadding(el: Element): Boolean {
        val pv = el.androidAttr("paddingVertical")
        if (pv == "@dimen/item_padding_vertical") return true
        return el.androidAttr("paddingTop") == "@dimen/item_padding_vertical" &&
            el.androidAttr("paddingBottom") == "@dimen/item_padding_vertical"
    }

    @Test
    fun `dimens define page_bottom_padding and proxy_list_bottom_padding`() {
        val doc = parseXml("design/src/main/res/values/dimens.xml")
        val dimens = doc.getElementsByTagName("dimen").elements()
            .associate { it.getAttribute("name") to it.textContent.trim() }

        assertEquals("16dp", dimens["page_bottom_padding"])
        assertEquals("88dp", dimens["proxy_list_bottom_padding"])
    }

    @Test
    fun `row templates keep vertical padding and trailing margin on text container`() {
        val cases = listOf(
            Triple("preference_switch.xml", "@id/switch_view", true),
            Triple("adapter_app.xml", "@id/switch_view", true),
            Triple("adapter_connectivity_stats.xml", "@id/clear_view", false),
            Triple("adapter_provider.xml", "@id/elapsed_view", true),
        )
        val errors = mutableListOf<String>()
        for ((fileName, toStartOf, requireMarginEnd) in cases) {
            val doc = parseXml("design/src/main/res/layout/$fileName")
            val textContainer = doc.getElementsByTagName("LinearLayout").elements()
                .firstOrNull { it.androidAttr("layout_toStartOf") == toStartOf }
            if (textContainer == null) {
                errors += "$fileName: missing LinearLayout with layout_toStartOf=$toStartOf"
                continue
            }
            if (!hasVerticalItemPadding(textContainer)) {
                errors += "$fileName: text LinearLayout missing paddingTop/paddingBottom=@dimen/item_padding_vertical"
            }
            if (requireMarginEnd && textContainer.androidAttr("layout_marginEnd") != "@dimen/item_midden_margin") {
                errors += "$fileName: text LinearLayout missing layout_marginEnd=@dimen/item_midden_margin"
            }
        }
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    @Test
    fun `scroll and list screens add page_bottom_padding on top of bottom inset`() {
        val targets = listOf(
            "design_settings_common.xml" to "content",
            "design_settings_overide.xml" to "content",
            "design_settings_meta_feature.xml" to "content",
            "design_settings.xml" to "scroll_root",
            "common_recycler_list.xml" to "recycler_list",
            "design_connections.xml" to "recycler_list",
            "design_logs.xml" to "recycler_list",
            "design_logcat.xml" to "recycler_list",
            "design_debug.xml" to "recycler_list",
            "design_app_crashed.xml" to "scroll_root",
            "design_running_config.xml" to "scroll_root",
        )
        val errors = mutableListOf<String>()
        for ((fileName, viewId) in targets) {
            val doc = parseXml("design/src/main/res/layout/$fileName")
            val view = findById(doc, viewId)
            if (view == null) {
                errors += "$fileName: missing view @$viewId"
                continue
            }
            val paddingBottom = view.androidAttr("paddingBottom").orEmpty()
            if (!paddingBottom.contains("insets.bottom") || !paddingBottom.contains("@dimen/page_bottom_padding")) {
                errors += "$fileName#$viewId: expected paddingBottom combining insets.bottom + @dimen/page_bottom_padding, got '$paddingBottom'"
            }
        }

        // design_properties.xml inner LinearLayout has no id
        run {
            val doc = parseXml("design/src/main/res/layout/design_properties.xml")
            val scrollRoot = findById(doc, "scroll_root")
            val inner = scrollRoot?.getElementsByTagName("LinearLayout")?.elements()?.firstOrNull()
            val paddingBottom = inner?.androidAttr("paddingBottom").orEmpty()
            if (!paddingBottom.contains("insets.bottom") || !paddingBottom.contains("@dimen/page_bottom_padding")) {
                errors += "design_properties.xml inner LinearLayout: expected paddingBottom combining insets.bottom + @dimen/page_bottom_padding, got '$paddingBottom'"
            }
        }

        // design_settings.xml must set clipToPadding="false" on scroll_root
        run {
            val doc = parseXml("design/src/main/res/layout/design_settings.xml")
            val scrollRoot = findById(doc, "scroll_root")
            if (scrollRoot?.androidAttr("clipToPadding") != "false") {
                errors += "design_settings.xml#scroll_root: expected android:clipToPadding=\"false\""
            }
        }

        // settings common/overide/meta_feature scroll_root should fill parent height
        for (fileName in listOf(
            "design_settings_common.xml",
            "design_settings_overide.xml",
            "design_settings_meta_feature.xml",
        )) {
            val doc = parseXml("design/src/main/res/layout/$fileName")
            val scrollRoot = findById(doc, "scroll_root")
            if (scrollRoot?.androidAttr("layout_height") != "match_parent") {
                errors += "$fileName#scroll_root: expected android:layout_height=\"match_parent\""
            }
        }

        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    @Test
    fun `bottom sheet dialogs declare non-zero bottom padding`() {
        val errors = mutableListOf<String>()

        val regionDoc = parseXml("design/src/main/res/layout/dialog_proxy_region.xml")
        val regionList = findById(regionDoc, "region_list")
        assertNotNull("dialog_proxy_region.xml missing region_list", regionList)
        if (regionList?.androidAttr("paddingBottom") != "@dimen/page_bottom_padding") {
            errors += "dialog_proxy_region.xml#region_list: expected paddingBottom=@dimen/page_bottom_padding"
        }

        for (fileName in listOf(
            "dialog_profiles_menu.xml",
            "dialog_files_menu.xml",
            "dialog_runtime_yaml_menu.xml",
        )) {
            val doc = parseXml("design/src/main/res/layout/$fileName")
            val rootLinear = doc.getElementsByTagName("LinearLayout").elements().firstOrNull()
            if (rootLinear?.androidAttr("paddingBottom") != "@dimen/page_bottom_padding") {
                errors += "$fileName root LinearLayout: expected paddingBottom=@dimen/page_bottom_padding"
            }
        }

        val toolsDoc = parseXml("design/src/main/res/layout/dialog_proxy_tools.xml")
        val toolsLinear = toolsDoc.getElementsByTagName("LinearLayout").elements().firstOrNull()
        if (toolsLinear?.androidAttr("paddingBottom") != "16dp") {
            errors += "dialog_proxy_tools.xml root LinearLayout: expected paddingBottom=16dp"
        }

        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    @Test
    fun `proxy fab, proxy list, and bottom sheet dialog apply bottom insets`() {
        val errors = mutableListOf<String>()

        val proxyDesign = readText("design/src/main/java/com/github/kr328/clash/design/ProxyDesign.kt")
        if (!proxyDesign.contains("BR.insets") ||
            !proxyDesign.contains("surface.insets.bottom") ||
            !proxyDesign.contains("bottomMargin")
        ) {
            errors += "ProxyDesign.kt must observe BR.insets and update scrollToCurrentFab bottomMargin using surface.insets.bottom"
        }

        val proxyPageAdapter = readText("design/src/main/java/com/github/kr328/clash/design/adapter/ProxyPageAdapter.kt")
        if (!proxyPageAdapter.contains("R.dimen.proxy_list_bottom_padding") ||
            !proxyPageAdapter.contains("surface.insets.bottom")
        ) {
            errors += "ProxyPageAdapter.kt must add R.dimen.proxy_list_bottom_padding on top of surface.insets.bottom"
        }

        val dialogs = readText("design/src/main/java/com/github/kr328/clash/design/dialog/Dialogs.kt")
        if (!dialogs.contains("private var insets: Insets? = null")) {
            errors += "Dialogs.kt AppBottomSheetDialog should initialize insets as Insets? = null"
        }

        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    @Test
    fun `fixed layouts avoid match_parent heights and overlapping toolbar items`() {
        val errors = mutableListOf<String>()

        val filesMenuDoc = parseXml("design/src/main/res/layout/dialog_files_menu.xml")
        val filesMenuLinear = filesMenuDoc.getElementsByTagName("LinearLayout").elements().firstOrNull()
        if (filesMenuLinear?.androidAttr("layout_height") != "wrap_content") {
            errors += "dialog_files_menu.xml root LinearLayout must use wrap_content height"
        }
        filesMenuDoc.getElementsByTagName("com.github.kr328.clash.design.view.LargeActionLabel").elements()
            .forEachIndexed { idx, el ->
                if (el.androidAttr("layout_height") != "wrap_content") {
                    errors += "dialog_files_menu.xml LargeActionLabel[$idx] must use wrap_content height"
                }
            }

        val prefDoc = parseXml("design/src/main/res/layout/preference_clickable.xml")
        val prefLinear = prefDoc.getElementsByTagName("LinearLayout").elements().firstOrNull()
        if (prefLinear?.androidAttr("layout_height") != "wrap_content") {
            errors += "preference_clickable.xml root LinearLayout must use wrap_content height"
        }

        val runningDoc = parseXml("design/src/main/res/layout/design_running_config.xml")
        val appBar = findById(runningDoc, "activity_bar_layout")
        val innerRow = appBar?.getElementsByTagName("LinearLayout")?.elements()?.firstOrNull()
        if (innerRow?.androidAttr("orientation") != "horizontal") {
            errors += "design_running_config.xml activity_bar_layout must wrap bar and share icon in a horizontal LinearLayout"
        }
        val includeEl = innerRow?.getElementsByTagName("include")?.elements()?.firstOrNull()
        if (includeEl?.androidAttr("layout_width") != "0dp" || includeEl.androidAttr("layout_weight") != "1") {
            errors += "design_running_config.xml include common_activity_bar must use layout_width=0dp and layout_weight=1"
        }

        val profileDoc = parseXml("design/src/main/res/layout/adapter_profile.xml")
        val profileRaw = readText("design/src/main/res/layout/adapter_profile.xml")
        if (profileRaw.contains("profile.total/1000")) {
            errors += "adapter_profile.xml must not divide by integer (profile.total/1000)"
        }
        if (profileDoc.getElementsByTagName("com.google.android.material.progressindicator.LinearProgressIndicator").length == 0) {
            errors += "adapter_profile.xml must keep LinearProgressIndicator"
        }

        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }
}
