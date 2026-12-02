package com.github.kr328.clash.service.runtimeyaml

import java.io.File

object RuntimeYamlImporter {
    fun writeCandidate(destination: File, source: File, alreadyValidated: Boolean = false) {
        require(source.isFile) { "Runtime YAML is not available" }
        val sourceLength = source.length()
        require(sourceLength <= RuntimeYamlValidator.MAX_RUNTIME_YAML_BYTES) {
            "Runtime YAML is larger than 10 MB"
        }
        destination.parentFile?.mkdirs()
        if (alreadyValidated) {
            source.copyTo(destination, overwrite = true)
        } else {
            val content = source.readText(Charsets.UTF_8)
            RuntimeYamlValidator.validate(content, byteLength = sourceLength.toInt())
            destination.writeText(content, Charsets.UTF_8)
        }
    }
}
