package com.github.kr328.clash

import com.github.kr328.clash.service.model.Profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportSchemeValidationTest {
    @Test
    fun `url profile accepts http and https with host`() {
        assertTrue(validateImportUrl(Profile.Type.Url, "https://example.com/sub.yaml"))
        assertTrue(validateImportUrl(Profile.Type.Url, "http://127.0.0.1:8080/config"))
        assertTrue(validateImportUrl(Profile.Type.Url, "  HTTPS://sub.example.org/path?a=1  "))
    }

    @Test
    fun `url profile rejects missing host or unsafe scheme`() {
        assertFalse(validateImportUrl(Profile.Type.Url, ""))
        assertFalse(validateImportUrl(Profile.Type.Url, null))
        assertFalse(validateImportUrl(Profile.Type.Url, "javascript:alert(1)"))
        assertFalse(validateImportUrl(Profile.Type.Url, "file:///etc/passwd"))
        assertFalse(validateImportUrl(Profile.Type.Url, "https:///no-host"))
        assertFalse(validateImportUrl(Profile.Type.Url, "not a url"))
    }

    @Test
    fun `parseImportSchemeRequest handles file and url types`() {
        val urlReq = parseImportSchemeRequest("url", "https://example.com/a.yaml", "  My Sub  ")
        assertNotNull(urlReq)
        assertEquals(Profile.Type.Url, urlReq!!.type)
        assertEquals("https://example.com/a.yaml", urlReq.url)
        assertEquals("My Sub", urlReq.name)

        val fileReq = parseImportSchemeRequest("file", "content://com.example/provider/1", "")
        assertNotNull(fileReq)
        assertEquals(Profile.Type.File, fileReq!!.type)
        assertNull(fileReq.name)

        assertFalse(validateImportUrl(Profile.Type.File, "file:///etc/passwd"))
        assertFalse(validateImportUrl(Profile.Type.File, "/data/local/tmp/config.yaml"))
        assertNull(parseImportSchemeRequest("url", "ftp://example.com/a.yaml", "Bad"))
    }
}
