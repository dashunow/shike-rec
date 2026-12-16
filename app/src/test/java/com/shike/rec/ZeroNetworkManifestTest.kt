package com.shike.rec

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class ZeroNetworkManifestTest {

    private fun resolveMainFile(relativePath: String): File {
        val direct = File("src/main/$relativePath")
        if (direct.exists()) return direct
        val fromRoot = File("app/src/main/$relativePath")
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("找不到目标文件: src/main/$relativePath 或 app/src/main/$relativePath (user.dir=${System.getProperty("user.dir")})")
    }

    @Test
    fun androidManifest_stripsAllNetworkPermissions_andGrantsNone() {
        val manifestFile = resolveMainFile("AndroidManifest.xml")
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val doc = factory.newDocumentBuilder().parse(manifestFile)

        val androidNs = "http://schemas.android.com/apk/res/android"
        val toolsNs = "http://schemas.android.com/tools"
        val networkPermissions = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE"
        )

        val removedSet = mutableSetOf<String>()
        val permissionTagNames = listOf("uses-permission", "uses-permission-sdk-23")

        for (tagName in permissionTagNames) {
            val nodes = doc.getElementsByTagName(tagName)
            for (i in 0 until nodes.length) {
                val element = nodes.item(i) as? Element ?: continue
                val permName = element.getAttributeNS(androidNs, "name")
                    .ifEmpty { element.getAttribute("android:name") }
                val toolsNode = element.getAttributeNS(toolsNs, "node")
                    .ifEmpty { element.getAttribute("tools:node") }

                if (permName in networkPermissions) {
                    assertEquals(
                        "网络权限 $permName 必须仅以 tools:node=\"remove\" 出现，不得实际声明",
                        "remove",
                        toolsNode
                    )
                    assertEquals(
                        "网络权限移除指令必须位于 <uses-permission> 标签中",
                        "uses-permission",
                        tagName
                    )
                    removedSet.add(permName)
                }
            }
        }

        assertEquals(
            "AndroidManifest.xml 必须显式包含全部 3 项网络权限的 tools:node=\"remove\" 硬锁",
            networkPermissions,
            removedSet
        )

        val appElement = doc.getElementsByTagName("application").item(0) as Element
        assertEquals(
            "AndroidManifest.xml 必须关闭 allowBackup",
            "false",
            appElement.getAttributeNS(androidNs, "allowBackup")
        )
        assertEquals(
            "AndroidManifest.xml 必须配置 fullBackupContent 以覆盖 API 28-30",
            "@xml/backup_rules",
            appElement.getAttributeNS(androidNs, "fullBackupContent")
        )
        assertEquals(
            "AndroidManifest.xml 必须配置 dataExtractionRules 以覆盖 API 31+",
            "@xml/data_extraction_rules",
            appElement.getAttributeNS(androidNs, "dataExtractionRules")
        )
        assertTrue(
            "res/xml/backup_rules.xml 必须存在",
            resolveMainFile("res/xml/backup_rules.xml").isFile
        )
    }

    @Test
    fun offlineLegalRawTexts_existNonEmpty_andContainKeyAttributions() {
        val rawFiles = listOf(
            "res/raw/legal_terms_of_use.txt",
            "res/raw/legal_privacy_offline.txt",
            "res/raw/legal_open_source_notices.txt"
        )

        val contents = rawFiles.associateWith { rel ->
            val file = resolveMainFile(rel)
            assertTrue("法律/许可文本文件不存在: ${file.path}", file.isFile)
            val text = file.readText(Charsets.UTF_8)
            assertTrue("法律/许可文本过短 (${text.length} chars): $rel", text.trim().length > 500)
            text
        }

        val noticesText = contents.getValue("res/raw/legal_open_source_notices.txt")
        val requiredAttributions = listOf("DashuNOW", "Apache", "RNNoise", "WebRTC", "DeepFilterNet")
        for (keyword in requiredAttributions) {
            assertTrue(
                "开源许可声明缺少关键署名或组件名: $keyword",
                noticesText.contains(keyword)
            )
        }

        val termsText = contents.getValue("res/raw/legal_terms_of_use.txt")
        assertTrue("用户协议应包含版权方 DashuNOW", termsText.contains("DashuNOW"))
        assertTrue("用户协议应包含 Apache 许可说明", termsText.contains("Apache"))
    }
}
