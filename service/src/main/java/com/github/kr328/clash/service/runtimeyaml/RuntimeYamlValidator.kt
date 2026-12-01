package com.github.kr328.clash.service.runtimeyaml

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException

internal object RuntimeYamlValidator {
    const val MAX_RUNTIME_YAML_BYTES = 10L * 1024L * 1024L

    fun validate(content: String) {
        require(content.isNotEmpty()) { "运行时 YAML 为空" }
        require(content.toByteArray(Charsets.UTF_8).size <= MAX_RUNTIME_YAML_BYTES) {
            "运行时 YAML 大小超过 10 MB"
        }
        val loaded = try {
            Yaml(SafeConstructor(LoaderOptions())).load<Any?>(content)
        } catch (_: YAMLException) {
            error("运行时 YAML 顶层必须是键值映射")
        }
        require(loaded is Map<*, *> && loaded.isNotEmpty()) {
            "运行时 YAML 顶层必须是键值映射"
        }
    }
}
