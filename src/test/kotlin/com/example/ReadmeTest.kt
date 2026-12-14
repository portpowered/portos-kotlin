package com.example

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class ReadmeTest {
    @Test
    fun readmeShowsTheIntegrationTestVerbatim() {
        val readme = File("README.md").readText().replace("\r\n", "\n")
        val test = File("src/test/kotlin/com/example/IntegrationTest.kt").readText().replace("\r\n", "\n").trimEnd()
        assertTrue("```kotlin\n$test\n```" in readme, "README's Testing your integration section must match IntegrationTest.kt")
    }
}
