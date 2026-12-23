package com.vk.doppler.cli

import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.vk.doppler.editor.DopplerFileSystem
import com.vk.doppler.editor.DopplerSecretsEditorService
import com.vk.doppler.editor.SecretsDocumentFormat
import com.vk.doppler.service.DopplerService
import com.vk.doppler.service.DopplerStatus
import com.vk.doppler.settings.DopplerSettings
import org.junit.Assume.assumeFalse
import java.nio.file.Files

class DopplerCliExecutionTest : BasePlatformTestCase() {
    fun `test update check compares stable releases numerically without authentication`() {
        assumeFalse(SystemInfo.isWindows)
        val cli =
            cli(
                """
                case "${'$'}*" in
                  --version) printf 'v3.9.0\n' ;;
                  'changelog --json --no-check-version') printf '%s' '{"v3.9.0":{},"v3.10.0":{},"v4.0.0-beta.1":{}}' ;;
                  *) exit 1 ;;
                esac
                """.trimIndent(),
            )
        assertEquals(DopplerCliUpdate("v3.9.0", "v3.10.0"), cli.checkForUpdate())
        assertTrue(cli.checkForUpdate().available)
        assertFalse(DopplerCliUpdate("v3.10.0", "v3.10.0").available)
        assertFalse(DopplerCliUpdate("v3.11.0", "v3.10.0").available)
    }

    fun `test update check rejects missing or malformed release metadata`() {
        assumeFalse(SystemInfo.isWindows)
        for (response in listOf("{}", "[]", "not-json", "{\"untrusted\":{}}")) {
            val cli = cli("if [ \"${'$'}1\" = --version ]; then printf v3.9.0; else printf '%s' '$response'; fi")
            try {
                cli.checkForUpdate()
                fail("Expected invalid changelog to be rejected")
            } catch (error: DopplerCliException) {
                assertEquals(DopplerCliException.Kind.GENERIC, error.kind)
            }
        }
        try {
            cli("printf development").checkForUpdate()
            fail("Expected unsupported installed version to be rejected")
        } catch (error: DopplerCliException) {
            assertEquals(DopplerCliException.Kind.GENERIC, error.kind)
        }
    }

    fun `test update invokes only the CLI updater and reads the resulting version`() {
        assumeFalse(SystemInfo.isWindows)
        val cli =
            cli(
                """
                case "${'$'}*" in
                  'update --json --no-check-version') printf '{}' ;;
                  --version) printf v3.10.0 ;;
                  *) exit 1 ;;
                esac
                """.trimIndent(),
            )
        assertEquals("v3.10.0", cli.update())
        try {
            cli("printf '%s' '{\"error\":\"Update denied\"}'; exit 1").update()
            fail("Expected updater failure")
        } catch (error: DopplerCliException) {
            assertEquals("Update denied", error.message)
        }
    }

    fun `test CLI update preference defaults on and preserves a saved opt out`() {
        val settings = DopplerSettings()
        assertTrue(settings.checkForCliUpdates)
        settings.checkForCliUpdates = false
        val restored = DopplerSettings()
        restored.loadState(settings.state.copy())
        assertFalse(restored.checkForCliUpdates)
    }

    fun `test tree validated config open skips the redundant account preflight`() {
        checkTreeValidatedConfigOpen("stable", listOf("secrets", "me"), expectedAuthChange = false)
    }

    fun `test tree validated config open discards secrets when the account changed`() {
        checkTreeValidatedConfigOpen("changed", listOf("secrets", "me"), expectedAuthChange = true)
    }

    fun `test failed tree validated config open still detects an account change`() {
        checkTreeValidatedConfigOpen("failed-and-changed", listOf("secrets", "me"), expectedAuthChange = true)
    }

    private fun checkTreeValidatedConfigOpen(
        mode: String,
        expectedCalls: List<String>,
        expectedAuthChange: Boolean,
    ) {
        assumeFalse(SystemInfo.isWindows)
        val executable = Files.createTempFile("doppler-open-test-", ".sh")
        val calls = Files.createTempFile("doppler-open-calls-", ".txt")
        Disposer.register(testRootDisposable) {
            Files.deleteIfExists(executable)
            Files.deleteIfExists(calls)
        }
        Files.writeString(
            executable,
            """
            #!/bin/sh
            printf '%s\n' "${'$'}1" >> '$calls'
            case "${'$'}1" in
              me)
                account=test
                if [ '$mode' != stable ]; then account=other; fi
                printf '{"slug":"%s","type":"personal","token_preview":"synthetic","workplace":{"slug":"test"}}' "${'$'}account"
                ;;
              secrets)
                if [ '$mode' = failed-and-changed ]; then
                  printf '%s' '{"error":"Config unavailable"}'
                  exit 1
                fi
                printf '{}'
                ;;
              *) exit 1 ;;
            esac
            """.trimIndent(),
        )
        assertTrue(executable.toFile().setExecutable(true))
        val settings = DopplerSettings.getInstance()
        val originalPath = settings.cliPath
        try {
            settings.cliPath = executable.toString()
            val expectedContext =
                cli(
                    """printf '%s' '{"slug":"test","type":"personal","token_preview":"synthetic","workplace":{"slug":"test"}}'""",
                ).authContextId()
            if (expectedAuthChange) {
                try {
                    DopplerService.getInstance().loadSecretsAfterTreeValidation(
                        "open-test",
                        mode,
                        expectedContext,
                    )
                    fail("Expected changed account to discard the loaded secrets")
                } catch (error: DopplerCliException) {
                    assertEquals(DopplerCliException.Kind.AUTH_CONTEXT_CHANGED, error.kind)
                }
            } else {
                val snapshot =
                    DopplerService.getInstance().loadSecretsAfterTreeValidation(
                        "open-test",
                        mode,
                        expectedContext,
                    )
                assertEquals(expectedContext, snapshot.authContextId)
                assertEmpty(snapshot.secrets)
            }
            assertEquals(expectedCalls, Files.readAllLines(calls))
        } finally {
            settings.cliPath = originalPath
        }
    }

    fun `test auto refresh makes only two account checks and one secrets read`() {
        checkAutoRefreshCalls("stable", listOf("me", "secrets", "me"), false)
    }

    fun `test auto refresh rejects account change before reading secrets`() {
        checkAutoRefreshCalls("before", listOf("me"), true)
    }

    fun `test auto refresh rejects account change during secrets read`() {
        checkAutoRefreshCalls("after", listOf("me", "secrets", "me"), true)
    }

    fun `test auto refresh reports generic failure without invalidating unrelated configs`() {
        checkAutoRefreshCalls("generic", listOf("me", "secrets", "me"), true, false)
    }

    private fun checkAutoRefreshCalls(
        mode: String,
        expectedCalls: List<String>,
        invalidated: Boolean,
        otherInvalidated: Boolean = invalidated,
    ) {
        assumeFalse(SystemInfo.isWindows)
        val executable = Files.createTempFile("doppler-refresh-test-", ".sh")
        val calls = Files.createTempFile("doppler-refresh-calls-", ".txt")
        Disposer.register(testRootDisposable) {
            Files.deleteIfExists(executable)
            Files.deleteIfExists(calls)
        }
        Files.writeString(
            executable,
            """
            #!/bin/sh
            printf '%s\n' "${'$'}1" >> '$calls'
            case "${'$'}1" in
              me)
                account=test
                if [ '$mode' = before ] || { [ '$mode' = after ] && [ "${'$'}(wc -l < '$calls')" -ge 3 ]; }; then
                  account=other
                fi
                printf '{"slug":"%s","type":"personal","token_preview":"synthetic","workplace":{"slug":"test"}}' "${'$'}account"
                ;;
                            secrets)
                                if [ '$mode' = generic ]; then
                                    printf '%s' '{"error":"Config unavailable"}'
                                    exit 1
                                fi
                                printf '{}'
                                ;;
              *) exit 1 ;;
            esac
            """.trimIndent(),
        )
        assertTrue(executable.toFile().setExecutable(true))
        val settings = DopplerSettings.getInstance()
        val originalPath = settings.cliPath
        try {
            settings.cliPath = executable.toString()
            // Establish the expected identity independently of the refresh under test.
            val identity =
                cli(
                    """printf '%s' '{"slug":"test","type":"personal","token_preview":"synthetic","workplace":{"slug":"test"}}'""",
                ).authContextId()
            val file = DopplerFileSystem.getInstance().obtain("refresh-test", mode, identity)
            file.setServerContent(SecretsDocumentFormat.serialize(emptyMap()), emptyMap())
            val other = DopplerFileSystem.getInstance().obtain("refresh-test", "$mode-other", identity)
            assertEquals(!invalidated, DopplerSecretsEditorService.getInstance(project).refreshFromServer(file))
            assertEquals(expectedCalls, Files.readAllLines(calls))
            assertEquals(invalidated, file.isInvalidated)
            assertEquals(otherInvalidated, other.isInvalidated)
        } finally {
            settings.cliPath = originalPath
        }
    }

    fun `test tree reload checks account once and never requests version`() {
        assumeFalse(SystemInfo.isWindows)
        val executable = Files.createTempFile("doppler-tree-test-", ".sh")
        val calls = Files.createTempFile("doppler-tree-calls-", ".txt")
        Disposer.register(testRootDisposable) {
            Files.deleteIfExists(executable)
            Files.deleteIfExists(calls)
        }
        Files.writeString(
            executable,
            """
            #!/bin/sh
            printf '%s\n' "${'$'}1" >> '$calls'
            case "${'$'}1" in
              me) printf '%s' '{"slug":"test","type":"personal","token_preview":"synthetic","workplace":{"slug":"test"}}' ;;
              projects|configs) printf '[]' ;;
              --version) printf 'test-version' ;;
              *) exit 1 ;;
            esac
            """.trimIndent(),
        )
        assertTrue(executable.toFile().setExecutable(true))
        val settings = DopplerSettings.getInstance()
        val originalPath = settings.cliPath
        try {
            settings.cliPath = executable.toString()
            val service = DopplerService.getInstance()
            val report = service.checkStatus(includeVersion = false)
            assertEquals(DopplerStatus.READY, report.status)
            assertNotNull(report.authContextId)
            assertNull(report.detail)
            service.listTreeProjects()
            service.listConfigs("test-project")
            assertEquals(listOf("me", "projects", "configs"), Files.readAllLines(calls))
            val connection = service.checkStatus()
            assertEquals("test-version", connection.detail)
            assertEquals("test", connection.account?.slug)
            assertEquals("personal", connection.account?.type)
            assertEquals("test", connection.account?.workplaceSlug)
            assertEquals(listOf("me", "projects", "configs", "me", "--version"), Files.readAllLines(calls))
        } finally {
            settings.cliPath = originalPath
        }
    }

    fun `test CLI logging setting defaults off and survives state reload`() {
        val settings = DopplerSettings()
        assertFalse(settings.logCliCalls)
        settings.logCliCalls = true
        val restored = DopplerSettings()
        restored.loadState(settings.state.copy())
        assertTrue(restored.logCliCalls)
    }

    private fun cli(script: String): DopplerCli {
        val executable = Files.createTempFile("doppler-test-", ".sh")
        Disposer.register(testRootDisposable) { Files.deleteIfExists(executable) }
        Files.writeString(executable, "#!/bin/sh\n$script\n")
        assertTrue(executable.toFile().setExecutable(true))
        return DopplerCli(executable.toString())
    }

    fun `test account info exposes identity and workplace name without token preview`() {
        assumeFalse(SystemInfo.isWindows)
        val cli =
            cli(
                """printf '%s' '{"name":"VK-MacBook-Air-M4-13","slug":"alice","type":"personal","token_preview":"synthetic-preview","workplace":{"slug":"team","name":"Example Team"}}'""",
            )
        val account = cli.accountInfo()
        assertEquals("alice", account.slug)
        assertEquals("VK-MacBook-Air-M4-13", account.name)
        assertEquals("Example Team", account.workplaceName)
        assertEquals(cli.authContextId(), account.authContextId)
        assertFalse(account.toString().contains("synthetic-preview"))
    }

    fun `test incomplete account information is rejected`() {
        assumeFalse(SystemInfo.isWindows)
        try {
            cli("""printf '%s' '{"slug":"alice","type":"personal","workplace":{"slug":"team"}}'""").accountInfo()
            fail("Expected invalid account response to fail")
        } catch (error: DopplerCliException) {
            assertEquals("The Doppler CLI returned incomplete account information.", error.message)
        }
    }

    fun `test auth context fingerprint ignores volatile me fields`() {
        val first =
            cli(
                "printf '%s' '{\"slug\":\"alice\",\"type\":\"personal\",\"token_preview\":\"dp.preview\"," +
                    "\"workplace\":{\"slug\":\"team\"},\"created_at\":\"yesterday\",\"last_seen_at\":\"one\"}'",
            )
        val second =
            cli(
                "printf '%s' '{\"slug\":\"alice\",\"type\":\"personal\",\"token_preview\":\"dp.preview\"," +
                    "\"workplace\":{\"slug\":\"team\"},\"created_at\":\"today\",\"last_seen_at\":\"two\"}'",
            )
        val otherAccount =
            cli(
                "printf '%s' '{\"slug\":\"bob\",\"type\":\"personal\",\"token_preview\":\"dp.other\"," +
                    "\"workplace\":{\"slug\":\"team\"}}'",
            )

        assertEquals(first.authContextId(), second.authContextId())
        assertFalse(first.authContextId() == otherAccount.authContextId())
    }

    fun `test empty read output is rejected instead of becoming an empty config`() {
        assumeFalse(SystemInfo.isWindows)
        val cli = cli("exit 0")
        try {
            cli.listSecrets("project", "config")
            fail("Expected DopplerCliException")
        } catch (expected: DopplerCliException) {
            assertEquals("The Doppler CLI returned no JSON output.", expected.message)
        }
    }

    fun `test downloaded environment rejects process environment controls`() {
        assumeFalse(SystemInfo.isWindows)
        val unsafeNames =
            listOf(
                "PATH",
                "path",
                "LD_PRELOAD",
                "lD_LIBRARY_PATH",
                "DYLD_INSERT_LIBRARIES",
                "dYlD_FRAMEWORK_PATH",
                "NODE_OPTIONS",
                "NODE_PATH",
                "JAVA_TOOL_OPTIONS",
                "JDK_JAVA_OPTIONS",
                "_JAVA_OPTIONS",
                "BASH_ENV",
                "PYTHONPATH",
                "PYTHONHOME",
                "PYTHONUSERBASE",
                "GIT_CONFIG_COUNT",
                "GIT_CONFIG_KEY_0",
                "GIT_CONFIG_VALUE_0",
                "GIT_CONFIG_PARAMETERS",
            )
        for (name in unsafeNames) {
            try {
                cli("""printf '%s' '{"$name":"synthetic"}'""").downloadEnvironment("project", "config")
                fail("Expected unsafe environment variable to be rejected")
            } catch (error: DopplerCliException) {
                assertEquals("Doppler returned an invalid environment variable.", error.message)
                assertFalse(error.message!!.contains(name))
            }
        }
    }

    fun `test downloaded environment validates names and string values`() {
        assumeFalse(SystemInfo.isWindows)
        assertEquals(
            mapOf("SAFE_NAME" to "synthetic"),
            cli("""printf '%s' '{"SAFE_NAME":"synthetic"}'""").downloadEnvironment("project", "config"),
        )

        val invalidResponses =
            listOf(
                """{"":"synthetic"}""",
                """{"HAS=EQUALS":"synthetic"}""",
                """{"HAS\u0000NUL":"synthetic"}""",
                """{"OBJECT":{}}""",
                """{"ARRAY":[]}""",
                """{"NULL":null}""",
                """{"NUMBER":7}""",
                """{"BOOLEAN":true}""",
            )
        for (response in invalidResponses) {
            try {
                cli("""printf '%s' '$response'""").downloadEnvironment("project", "config")
                fail("Expected invalid environment response to be rejected")
            } catch (error: DopplerCliException) {
                assertEquals("Doppler returned an invalid environment variable.", error.message)
            }
        }
    }

    fun `test a successful write may have no output`() {
        assumeFalse(SystemInfo.isWindows)
        val cli = cli("cat >/dev/null\nexit 0")
        cli.setSecret("project", "config", "A", "synthetic-value")
    }

    fun `test a successful deletion may have no output`() {
        assumeFalse(SystemInfo.isWindows)
        cli("exit 0").deleteSecrets("project", "config", listOf("A"))
    }

    fun `test names that look like flags are passed after the option terminator`() {
        assumeFalse(SystemInfo.isWindows)
        val marker = Files.createTempFile("doppler-args-", ".txt")
        Disposer.register(testRootDisposable) { Files.deleteIfExists(marker) }
        val cli = cli("printf '%s\\n' \"\$@\" > '$marker'\nif [ \"\$2\" = set ]; then cat >/dev/null; fi\nexit 0")

        for (name in listOf("--config", "-h")) {
            cli.setSecret("project", "config", name, "synthetic-value")
            assertEquals(
                listOf(
                    "secrets",
                    "set",
                    "--project",
                    "project",
                    "--config",
                    "config",
                    "--json",
                    "--no-check-version",
                    "--",
                    name,
                ),
                Files.readAllLines(marker),
            )
            cli.deleteSecrets("project", "config", listOf(name))
            assertEquals(
                listOf(
                    "secrets",
                    "delete",
                    "--yes",
                    "--project",
                    "project",
                    "--config",
                    "config",
                    "--json",
                    "--no-check-version",
                    "--",
                    name,
                ),
                Files.readAllLines(marker),
            )
        }

        for (name in listOf("A=B", "WITH SPACE", "")) {
            try {
                cli.setSecret("project", "config", name, "synthetic-value")
                fail("Expected DopplerCliException for set $name")
            } catch (_: DopplerCliException) {
            }
            try {
                cli.deleteSecrets("project", "config", listOf(name))
                fail("Expected DopplerCliException for delete $name")
            } catch (_: DopplerCliException) {
            }
        }
    }
}
