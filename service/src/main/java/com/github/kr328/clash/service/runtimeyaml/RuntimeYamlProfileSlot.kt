package com.github.kr328.clash.service.runtimeyaml

import com.github.kr328.clash.service.model.Profile
import java.util.UUID

object RuntimeYamlProfileSlot {
    const val SOURCE = "content://com.github.kr328.clash/runtime-yaml-webdav-managed-slot"
    const val SOURCE_ALL = "content://com.github.kr328.clash/runtime-yaml-webdav-managed-slot-all"
    val uuid: UUID = UUID.nameUUIDFromBytes(
        "clash-runtime-yaml-profile".toByteArray(Charsets.UTF_8)
    )
    val uuidAll: UUID = UUID.nameUUIDFromBytes(
        "clash-runtime-yaml-profile-all".toByteArray(Charsets.UTF_8)
    )

    data class Candidate(
        val uuid: UUID,
        val type: Profile.Type,
        val source: String,
        val active: Boolean,
    )

    fun resolve(existing: List<Candidate>): UUID? =
        resolveForSlot(existing, SOURCE, uuid)

    fun resolveAll(existing: List<Candidate>): UUID? =
        resolveForSlot(existing, SOURCE_ALL, uuidAll)

    fun isManagedPrimary(source: String): Boolean = source == SOURCE

    fun isHiddenCompanion(source: String): Boolean = source == SOURCE_ALL

    private fun resolveForSlot(
        existing: List<Candidate>,
        slotSource: String,
        wellKnownUuid: UUID,
    ): UUID? {
        val managed = existing.filter {
            it.type == Profile.Type.File && it.source == slotSource
        }
        return managed.firstOrNull { it.active }?.uuid
            ?: managed.firstOrNull { it.uuid == wellKnownUuid }?.uuid
            ?: managed.firstOrNull()?.uuid
            ?: wellKnownUuid.takeUnless { candidate -> existing.any { it.uuid == candidate } }
    }
}
