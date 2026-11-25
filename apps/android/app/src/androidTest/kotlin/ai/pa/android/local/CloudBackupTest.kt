package ai.pa.android.local

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import kotlin.concurrent.thread

@Suppress("DEPRECATION")
class CloudBackupTest : InstrumentationTestCase() {
    fun testAes256GcmRoundTripTamperAndWrongPassphrase() {
        val sample = "个人资料明文测试内容-PersonalAssistant-R2-2026".toByteArray(Charsets.UTF_8)
        val encrypted = CloudBackupCrypto.encrypt(sample, "StrongPass#2026", iterations = 20_000)
        assertTrue(encrypted.size > sample.size + 40)
        assertEquals("PABK", String(encrypted.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals(1.toByte(), encrypted[4])

        val decrypted = CloudBackupCrypto.decrypt(encrypted, "StrongPass#2026")
        assertTrue(sample.contentEquals(decrypted))

        // Wrong passphrase must fail
        try {
            CloudBackupCrypto.decrypt(encrypted, "WrongPass#2026")
            fail("Expected wrong passphrase to fail")
        } catch (_: CloudBackupException) {
        }

        // Tampered ciphertext byte must fail GCM auth
        val tamperedBody = encrypted.copyOf()
        tamperedBody[tamperedBody.lastIndex - 2] = (tamperedBody[tamperedBody.lastIndex - 2].toInt() xor 0xFF).toByte()
        try {
            CloudBackupCrypto.decrypt(tamperedBody, "StrongPass#2026")
            fail("Expected tampered ciphertext to fail")
        } catch (_: CloudBackupException) {
        }

        // Tampered header byte (AAD) must fail GCM auth
        val tamperedHeader = encrypted.copyOf()
        tamperedHeader[12] = (tamperedHeader[12].toInt() xor 0x01).toByte()
        try {
            CloudBackupCrypto.decrypt(tamperedHeader, "StrongPass#2026")
            fail("Expected tampered header AAD to fail")
        } catch (_: CloudBackupException) {
        }

        // Short passphrase rejected
        try {
            CloudBackupCrypto.encrypt(sample, "12345")
            fail("Expected short passphrase rejection")
        } catch (_: CloudBackupException) {
        }
    }

    fun testSplitKeyDerivationDeterminismDomainSeparationAndSessionBinding() {
        val (auth1, vault1) = CloudBackupCrypto.deriveAccountSecrets("Alice_01", "MySecret#2026")
        val (auth2, vault2) = CloudBackupCrypto.deriveAccountSecrets("alice_01 ", "MySecret#2026")
        val (authOther, vaultOther) = CloudBackupCrypto.deriveAccountSecrets("bob_02", "MySecret#2026")
        assertEquals(auth1, auth2)
        assertEquals(vault1, vault2)
        assertFalse("authVerifier and vaultPassphrase must be domain-separated", auth1 == vault1)
        assertFalse("different users with same password must get distinct auth verifiers", auth1 == authOther)
        assertFalse("different users with same password must get distinct vault keys", vault1 == vaultOther)

        val real = instrumentation.targetContext
        val prefix = "cloud-acct-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val settings = CloudBackupSettings(isolated)
            settings.saveAccountSession(
                rawEndpoint = "https://photo.qixingovo.cn/pa-backup/v1",
                username = "Alice_01",
                token = "pat_0123456789abcdef0123456789abcdef",
                derivedPassphrase = vault1,
            )
            val view = settings.view()
            assertTrue(view.loggedIn)
            assertEquals("alice_01", view.username)
            assertTrue(view.configured)
            val loaded = settings.load()
            assertEquals("alice_01", loaded.username)
            assertEquals("pat_0123456789abcdef0123456789abcdef", loaded.token)
            assertEquals(vault1, loaded.passphrase)

            settings.clearAccountSession()
            val afterLogout = settings.view()
            assertFalse(afterLogout.loggedIn)
            assertFalse(afterLogout.configured)
            assertFalse(afterLogout.autoWifiEnabled)
            assertEquals("", afterLogout.username)
        } finally {
            real.deleteSharedPreferences("$prefix-cloud_backup_v1")
        }
    }

    fun testSettingsKeyStoreEncryptionAndOriginBinding() {
        val real = instrumentation.targetContext
        val prefix = "cloud-settings-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                real.getSharedPreferences("$prefix-$name", mode)
        }
        try {
            val settings = CloudBackupSettings(isolated)
            val initial = settings.view()
            assertFalse(initial.configured)
            assertFalse(initial.autoWifiEnabled)
            assertEquals(CloudBackupConfig.DEFAULT_ENDPOINT, initial.endpoint)

            settings.save(
                rawEndpoint = "https://photo.qixingovo.cn/pa-backup/v1",
                newToken = "tok_test_1234567890abcdef1234567890",
                clearToken = false,
                newPassphrase = "MyBackupPass#2026",
                clearPassphrase = false,
                autoWifiEnabled = true,
            )
            val view = settings.view()
            assertTrue(view.configured)
            assertTrue(view.hasToken)
            assertTrue(view.hasPassphrase)
            assertTrue(view.autoWifiEnabled)

            val loaded = settings.load()
            assertEquals("tok_test_1234567890abcdef1234567890", loaded.token)
            assertEquals("MyBackupPass#2026", loaded.passphrase)
            assertTrue(loaded.toString().contains("[redacted]"))
            assertFalse(loaded.toString().contains("MyBackupPass"))

            // Changing origin without providing/clearing token must fail
            try {
                settings.save("https://other.example.com/pa-backup/v1", "", false, "", false)
                fail("Expected origin change without new/clear token to fail")
            } catch (_: IllegalArgumentException) {
            }
        } finally {
            real.deleteSharedPreferences("$prefix-cloud_backup_v1")
        }
    }

    fun testBlankRestoreAndSafetySnapshottedOverwriteRestore() {
        val real = instrumentation.targetContext
        val rootA = File(real.cacheDir, "r2-src-${UUID.randomUUID()}").apply { mkdirs() }
        val rootB = File(real.cacheDir, "r2-blank-${UUID.randomUUID()}").apply { mkdirs() }
        val rootC = File(real.cacheDir, "r2-existing-${UUID.randomUUID()}").apply { mkdirs() }
        fun ctx(dir: File) = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = dir
        }
        try {
            val storeA = LocalStore(ctx(rootA))
            storeA.saveFile("profile.md", "# 个人资料\n\n- **姓名**：备份测试用户\n", null)
            storeA.addTodo("检查云备份恢复", "明天 09:00")
            storeA.appendChat("user", "请帮我保存这条重要对话")

            val zipOut = ByteArrayOutputStream()
            BackupArchive.write(zipOut, storeA.exportFiles(), "0.8.0")
            val encrypted = CloudBackupCrypto.encrypt(zipOut.toByteArray(), "RestorePass#2026", iterations = 20_000)
            val decryptedZip = CloudBackupCrypto.decrypt(encrypted, "RestorePass#2026")

            // 1. Blank restore into Store B
            val storeB = LocalStore(ctx(rootB))
            val targetB = storeB.backupTargetSnapshot()
            assertTrue(targetB.blank)
            val safetyB = storeB.restoreFromValidatedBackup(decryptedZip, targetB, allowOverwrite = false, appVersion = "0.8.0")
            assertNull(safetyB)
            assertTrue(storeB.readFile("profile.md").str("content").contains("备份测试用户"))
            assertEquals(1, storeB.snapshot().rows("todos").size)
            assertTrue(storeB.snapshot().rows("events").any { it.str("content").contains("重要对话") })

            // 2. Non-blank Store C rejects overwrite when allowOverwrite=false
            val storeC = LocalStore(ctx(rootC))
            storeC.saveFile("profile.md", "# 个人资料\n\n- **姓名**：本机原有用户\n", null)
            val targetC = storeC.backupTargetSnapshot()
            assertFalse(targetC.blank)
            try {
                storeC.restoreFromValidatedBackup(decryptedZip, targetC, allowOverwrite = false, appVersion = "0.8.0")
                fail("Expected RESTORE_TARGET_NOT_BLANK")
            } catch (e: LocalStore.StoreException) {
                assertEquals("RESTORE_TARGET_NOT_BLANK", e.code)
            }
            assertTrue(storeC.readFile("profile.md").str("content").contains("本机原有用户"))

            // 3. Concurrent change detection rejects stale snapshot
            storeC.appendChat("user", "预览后的新消息")
            try {
                storeC.restoreFromValidatedBackup(decryptedZip, targetC, allowOverwrite = true, appVersion = "0.8.0")
                fail("Expected RESTORE_TARGET_CHANGED")
            } catch (e: LocalStore.StoreException) {
                assertEquals("RESTORE_TARGET_CHANGED", e.code)
            }

            // 4. Fresh target + allowOverwrite=true creates verified local safety backup then atomically restores
            val freshTargetC = storeC.backupTargetSnapshot()
            val safetyName = storeC.restoreFromValidatedBackup(decryptedZip, freshTargetC, allowOverwrite = true, appVersion = "0.8.0")
            assertNotNull(safetyName)
            val safetyFile = File(rootC, "assistant-safety-backups/$safetyName")
            assertTrue(safetyFile.isFile)
            val safetyPreview = BackupArchive.preview(ByteArrayInputStream(safetyFile.readBytes()))
            assertTrue(safetyPreview.events >= 1)
            assertTrue(storeC.readFile("profile.md").str("content").contains("备份测试用户"))
            assertEquals(1, storeC.snapshot().rows("todos").size)
        } finally {
            rootA.deleteRecursively()
            rootB.deleteRecursively()
            rootC.deleteRecursively()
        }
    }

    fun testClientEndToEndUploadListDownloadDecryptAgainstLocalHttpServer() {
        val real = instrumentation.targetContext
        val root = File(real.cacheDir, "r2-http-${UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
        }
        val expectedToken = "test_bearer_token_1234567890abcdef"
        var storedBlob: ByteArray? = null
        var storedSha = ""
        val server = ServerSocket(0)
        val port = server.localPort
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val worker = thread(isDaemon = true) {
            while (running.get()) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                try {
                    sock.use { s ->
                        val input = s.getInputStream()
                        val headerBuf = ByteArrayOutputStream()
                        var prev = 0
                        var match = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            match = when {
                                match == 0 && b == '\r'.code -> 1
                                match == 1 && b == '\n'.code -> 2
                                match == 2 && b == '\r'.code -> 3
                                match == 3 && b == '\n'.code -> 4
                                else -> 0
                            }
                            if (match == 4) break
                            prev = b
                        }
                        val headerText = headerBuf.toString("UTF-8")
                        val lines = headerText.split("\r\n")
                        val first = lines.firstOrNull().orEmpty().split(' ')
                        val method = first.getOrNull(0).orEmpty()
                        val path = first.getOrNull(1).orEmpty()
                        val headers = lines.drop(1).mapNotNull { l ->
                            val idx = l.indexOf(':')
                            if (idx > 0) l.substring(0, idx).trim().lowercase() to l.substring(idx + 1).trim() else null
                        }.toMap()
                        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                        val body = ByteArray(contentLen)
                        var offset = 0
                        while (offset < contentLen) {
                            val r = input.read(body, offset, contentLen - offset)
                            if (r < 0) break
                            offset += r
                        }
                        val out = s.getOutputStream()
                        fun send(code: Int, ctype: String, payload: ByteArray) {
                            val resp = "HTTP/1.1 $code OK\r\nContent-Type: $ctype\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                            out.write(resp.toByteArray(Charsets.US_ASCII))
                            out.write(payload)
                            out.flush()
                        }
                        if (headers["authorization"] != "Bearer $expectedToken") {
                            send(401, "application/json", """{"error":"UNAUTHORIZED"}""".toByteArray())
                            return@use
                        }
                        when {
                            method == "POST" && path == "/v1/backups" -> {
                                storedBlob = body
                                storedSha = CloudBackupCrypto.sha256Hex(body)
                                val json = """{"ok":true,"keptCount":1,"retention":10,"backup":{"id":"bk_local_001","createdAt":"2026-11-25T03:00:00Z","appVersion":"0.8.0","deviceLabel":"emu","trigger":"manual","cipherBytes":${body.size},"cipherSha256":"$storedSha","plaintextSha256":"","documents":2,"todos":1,"events":1}}"""
                                send(201, "application/json", json.toByteArray())
                            }
                            method == "GET" && path == "/v1/backups" -> {
                                val list = if (storedBlob == null) "[]" else """[{"id":"bk_local_001","createdAt":"2026-11-25T03:00:00Z","appVersion":"0.8.0","deviceLabel":"emu","trigger":"manual","cipherBytes":${storedBlob!!.size},"cipherSha256":"$storedSha","plaintextSha256":"","documents":2,"todos":1,"events":1}]"""
                                send(200, "application/json", """{"ok":true,"retention":10,"backups":$list}""".toByteArray())
                            }
                            method == "GET" && path == "/v1/backups/bk_local_001" -> {
                                send(200, "application/octet-stream", storedBlob ?: ByteArray(0))
                            }
                            method == "DELETE" && path == "/v1/backups/bk_local_001" -> {
                                storedBlob = null
                                send(200, "application/json", """{"ok":true,"deletedId":"bk_local_001"}""".toByteArray())
                            }
                            else -> send(404, "application/json", """{"error":"NOT_FOUND"}""".toByteArray())
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        try {
            val store = LocalStore(isolated)
            store.saveFile("profile.md", "# 个人资料\n\n- **姓名**：端到端加密验证\n", null)
            store.addTodo("验证云备份", "明天 10:00")
            val cfg = CloudBackupConfig(
                endpoint = "http://127.0.0.1:$port/v1",
                token = expectedToken,
                passphrase = "E2EPassphrase#2026",
                autoWifiEnabled = false,
            )
            val uploaded = CloudBackupClient.uploadBackup(store, cfg, "0.8.0")
            assertEquals("bk_local_001", uploaded.snapshot.id)
            assertNotNull(storedBlob)
            // Ensure server never saw plaintext
            val rawServerStr = String(storedBlob!!, Charsets.UTF_8)
            assertFalse(rawServerStr.contains("端到端加密验证"))
            assertFalse(rawServerStr.contains("验证云备份"))

            val (ret, list) = CloudBackupClient.listSnapshots(cfg)
            assertEquals(10, ret)
            assertEquals(1, list.size)

            val plainZip = CloudBackupClient.downloadAndDecrypt(cfg, list.single())
            val preview = BackupArchive.preview(ByteArrayInputStream(plainZip))
            assertTrue(preview.documents >= 1)
            assertEquals(1, preview.todos)

            CloudBackupClient.deleteSnapshot(cfg, "bk_local_001")
            assertEquals(0, CloudBackupClient.listSnapshots(cfg).second.size)
        } finally {
            running.set(false)
            runCatching { server.close() }
            worker.join(1000)
            root.deleteRecursively()
        }
    }
}
