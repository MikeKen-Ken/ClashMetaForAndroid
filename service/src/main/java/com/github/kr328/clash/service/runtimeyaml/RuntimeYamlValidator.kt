package com.github.kr328.clash.service.runtimeyaml

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.events.DocumentEndEvent
import org.yaml.snakeyaml.events.DocumentStartEvent
import org.yaml.snakeyaml.events.MappingEndEvent
import org.yaml.snakeyaml.events.MappingStartEvent
import org.yaml.snakeyaml.events.StreamEndEvent
import org.yaml.snakeyaml.events.StreamStartEvent
import org.yaml.snakeyaml.parser.ParserImpl
import org.yaml.snakeyaml.reader.StreamReader

internal object RuntimeYamlValidator {
    const val MAX_RUNTIME_YAML_BYTES = 10L * 1024L * 1024L

    fun validate(content: String, byteLength: Int = -1) {
        require(content.isNotEmpty()) { "运行时 YAML 为空" }
        val actualByteLength = if (byteLength >= 0) {
            byteLength.toLong()
        } else {
            content.toByteArray(Charsets.UTF_8).size.toLong()
        }
        require(actualByteLength <= MAX_RUNTIME_YAML_BYTES) {
            "运行时 YAML 大小超过 10 MB"
        }
        val options = LoaderOptions().apply {
            codePointLimit = MAX_RUNTIME_YAML_BYTES.toInt()
        }
        try {
            val parser = ParserImpl(StreamReader(content), options)
            if (parser.getEvent() !is StreamStartEvent) {
                error("运行时 YAML 顶层必须是键值映射")
            }
            if (parser.getEvent() !is DocumentStartEvent) {
                error("运行时 YAML 顶层必须是键值映射")
            }
            if (parser.getEvent() !is MappingStartEvent) {
                error("运行时 YAML 顶层必须是键值映射")
            }
            // Reject empty top-level mapping `{}` where MappingEndEvent immediately follows MappingStartEvent.
            val firstInner = parser.getEvent()
            if (firstInner == null || firstInner is MappingEndEvent) {
                error("运行时 YAML 顶层必须是键值映射")
            }
            var depth = 1
            var current = firstInner
            while (current != null && depth > 0) {
                when (current) {
                    is MappingStartEvent -> depth++
                    is MappingEndEvent -> depth--
                }
                if (depth > 0) {
                    current = parser.getEvent()
                }
            }
            if (depth != 0) {
                error("运行时 YAML 顶层必须是键值映射")
            }
            if (parser.getEvent() !is DocumentEndEvent) {
                error("运行时 YAML 顶层必须是键值映射")
            }
            if (parser.getEvent() !is StreamEndEvent) {
                error("运行时 YAML 顶层必须是键值映射")
            }
            if (parser.getEvent() != null) {
                error("运行时 YAML 顶层必须是键值映射")
            }
        } catch (_: YAMLException) {
            error("运行时 YAML 顶层必须是键值映射")
        }
    }
}
