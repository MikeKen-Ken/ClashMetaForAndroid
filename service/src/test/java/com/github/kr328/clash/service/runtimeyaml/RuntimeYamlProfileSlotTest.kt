package com.github.kr328.clash.service.runtimeyaml

import com.github.kr328.clash.service.model.Profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class RuntimeYamlProfileSlotTest {
    @Test
    fun primaryAndAllSlotsResolveIndependently() {
        val primary = RuntimeYamlProfileSlot.Candidate(
            uuid = RuntimeYamlProfileSlot.uuid,
            type = Profile.Type.File,
            source = RuntimeYamlProfileSlot.SOURCE,
            active = true,
        )
        val companion = RuntimeYamlProfileSlot.Candidate(
            uuid = RuntimeYamlProfileSlot.uuidAll,
            type = Profile.Type.File,
            source = RuntimeYamlProfileSlot.SOURCE_ALL,
            active = false,
        )
        val other = RuntimeYamlProfileSlot.Candidate(
            uuid = UUID.randomUUID(),
            type = Profile.Type.Url,
            source = "https://example.com/sub.yaml",
            active = false,
        )

        val candidates = listOf(other, primary, companion)
        assertNotEquals(RuntimeYamlProfileSlot.uuid, RuntimeYamlProfileSlot.uuidAll)
        assertEquals(RuntimeYamlProfileSlot.uuid, RuntimeYamlProfileSlot.resolve(candidates))
        assertEquals(RuntimeYamlProfileSlot.uuidAll, RuntimeYamlProfileSlot.resolveAll(candidates))
        assertTrue(RuntimeYamlProfileSlot.isManagedPrimary(primary.source))
        assertFalse(RuntimeYamlProfileSlot.isManagedPrimary(companion.source))
        assertTrue(RuntimeYamlProfileSlot.isHiddenCompanion(companion.source))
        assertFalse(RuntimeYamlProfileSlot.isHiddenCompanion(primary.source))
    }
}
