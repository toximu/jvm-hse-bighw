package ru.hse.logs.dsl

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class SourcesDslTest {

    @Test
    fun `builds specification example sources config`() {
        val inputs = sources {
            file("application") {
                path = "logs/app.log"
                mode = FOLLOW
                invalid = SKIP
            }
            file("archive") {
                path = "logs/archive.log"
                mode = ONCE
                invalid = FAIL
            }
            http("billing") {
                url = "http://localhost:8080/logs"
                poll = 2.seconds
                timeout = 5.seconds
                retry {
                    attempts = 3
                    delay = 1.seconds
                }
                maxResponseBytes = 1048576
                invalid = FAIL
            }
        }

        assertEquals(3, inputs.sources.size)

        val app = assertIs<FileSourceConfig>(inputs.sources[0])
        assertEquals("application", app.name)
        assertEquals("logs/app.log", app.path)
        assertEquals(FileMode.FOLLOW, app.mode)
        assertEquals(InvalidPolicy.SKIP, app.invalid)

        val archive = assertIs<FileSourceConfig>(inputs.sources[1])
        assertEquals(FileMode.ONCE, archive.mode)
        assertEquals(InvalidPolicy.FAIL, archive.invalid)

        val billing = assertIs<HttpSourceConfig>(inputs.sources[2])
        assertEquals("http://localhost:8080/logs", billing.url)
        assertEquals(2.seconds, billing.poll)
        assertEquals(5.seconds, billing.timeout)
        assertEquals(RetryConfig(3, 1.seconds), billing.retry)
        assertEquals(1_048_576L, billing.maxResponseBytes)
        assertEquals(InvalidPolicy.FAIL, billing.invalid)
    }

    @Test
    fun `rejects duplicate source names even across file and http`() {
        val ex = assertFailsWith<ConfigurationException> {
            sources {
                file("dup") { path = "a.log" }
                http("dup") { url = "http://localhost:8080/logs" }
            }
        }
        assertContains(ex.message!!, "dup")
    }

    @Test
    fun `rejects missing or blank file path`() {
        val missing = assertFailsWith<ConfigurationException> {
            sources { file("app") { mode = ONCE } }
        }
        assertContains(missing.message!!, "app")
        assertContains(missing.message!!, "path")

        val blank = assertFailsWith<ConfigurationException> {
            sources { file("app") { path = "   " } }
        }
        assertContains(blank.message!!, "app")
    }

    @Test
    fun `rejects invalid http settings with source and parameter names`() {
        val badUrl = assertFailsWith<ConfigurationException> {
            sources { http("api") { url = "ftp://example.com/logs" } }
        }
        assertContains(badUrl.message!!, "api")
        assertContains(badUrl.message!!, "url")

        val badPoll = assertFailsWith<ConfigurationException> {
            sources {
                http("api") {
                    url = "http://localhost:8080/logs"
                    poll = Duration.ZERO
                }
            }
        }
        assertContains(badPoll.message!!, "api")
        assertContains(badPoll.message!!, "poll")

        val badTimeout = assertFailsWith<ConfigurationException> {
            sources {
                http("api") {
                    url = "http://localhost:8080/logs"
                    timeout = (-1).seconds
                }
            }
        }
        assertContains(badTimeout.message!!, "api")
        assertContains(badTimeout.message!!, "timeout")

        val badBytes = assertFailsWith<ConfigurationException> {
            sources {
                http("api") {
                    url = "http://localhost:8080/logs"
                    maxResponseBytes = 0
                }
            }
        }
        assertContains(badBytes.message!!, "api")
        assertContains(badBytes.message!!, "maxResponseBytes")

        val badRetry = assertFailsWith<ConfigurationException> {
            sources {
                http("api") {
                    url = "http://localhost:8080/logs"
                    retry {
                        attempts = -1
                        delay = Duration.ZERO
                    }
                }
            }
        }
        assertContains(badRetry.message!!, "api")
        assertContains(badRetry.message!!, "attempts")
        assertContains(badRetry.message!!, "delay")
    }

    @Test
    fun `rejects duplicate retry block`() {
        assertFailsWith<ConfigurationException> {
            sources {
                http("api") {
                    url = "http://localhost:8080/logs"
                    retry { attempts = 1 }
                    retry { attempts = 2 }
                }
            }
        }
    }
}