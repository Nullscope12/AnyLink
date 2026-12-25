package com.anylink.downloader.engine

import com.anylink.downloader.model.AppSettings
import com.anylink.downloader.model.ScannedMedia
import com.anylink.downloader.scanner.SiteVideoScanner
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlin.random.Random

class HostResolversTest {
    @Test
    fun sanitizeFilename_removesUnsafeCharacters() {
        val cleaned = HostResolvers.sanitizeFilename("My: Video* <Test>?.mp4")
        assertFalse(cleaned.contains(':'))
        assertFalse(cleaned.contains('*'))
        assertFalse(cleaned.contains('?'))
        assertTrue(cleaned.endsWith(".mp4"))
    }

    @Test
    fun extractFilenameFromHeaders_prefersContentDisposition() {
        val name = HostResolvers.extractFilenameFromHeaders(
            url = "https://cdn.example.com/file?id=123",
            contentDisposition = """attachment; filename="Episode 01.mp4"""",
            contentType = "video/mp4",
        )
        assertEquals("Episode 01.mp4", name)
    }

    @Test
    fun isDirectFileCandidate_detectsVideoAndIgnoresHtml() {
        assertTrue(
            HostResolvers.isDirectFileCandidate(
                url = "https://cdn.example.com/clip.mp4",
                contentType = "video/mp4",
                contentDisposition = null,
            )
        )
        assertFalse(
            HostResolvers.isDirectFileCandidate(
                url = "https://example.com/watch",
                contentType = "text/html; charset=utf-8",
                contentDisposition = null,
            )
        )
    }

    @Test
    fun isTeraBoxUrl_recognizesMirrorsAndShareDomains() {
        assertTrue(HostResolvers.isTeraBoxUrl("https://terabox.com/s/1AbCdEf"))
        assertTrue(HostResolvers.isTeraBoxUrl("https://1024terabox.com/s/1AbCdEf"))
        assertTrue(HostResolvers.isTeraBoxUrl("https://teraboxlink.com/s/1AbCdEf"))
        assertTrue(HostResolvers.isTeraBoxUrl("https://terasharelink.com/s/1AbCdEf"))
        assertFalse(HostResolvers.isTeraBoxUrl("https://youtube.com/watch?v=123"))
    }

    @Test
    fun rewriteShareUrl_normalizesCloudLinks() {
        assertEquals(
            "https://pixeldrain.com/api/file/abc123?download",
            HostResolvers.rewriteShareUrl("https://pixeldrain.com/u/abc123"),
        )
        assertEquals(
            "https://drive.google.com/uc?export=download&id=xyz999",
            HostResolvers.rewriteShareUrl("https://drive.google.com/file/d/xyz999/view?usp=sharing"),
        )
        assertEquals(
            "https://www.dropbox.com/s/123/test.zip?dl=1",
            HostResolvers.rewriteShareUrl("https://www.dropbox.com/s/123/test.zip?dl=0"),
        )
    }

    @Test
    fun extractPinterestItemsFromPinData_prefersBestMp4AndHandlesImages() {
        val videoPin = Json.parseToJsonElement(
            """
            {
              "id": "123456",
              "title": "Sample Reel",
              "videos": {
                "video_list": {
                  "V_HLSV4": {"url": "https://v1.pinimg.com/videos/mc/hls/test.m3u8", "width": 720, "height": 1280},
                  "V_720P": {"url": "https://v1.pinimg.com/videos/mc/720p/test.mp4", "width": 720, "height": 1280, "duration": 15000}
                }
              }
            }
            """.trimIndent()
        ).jsonObject
        val (vidTitle, vidItems) = HostResolvers.extractPinterestItemsFromPinData(videoPin, "https://www.pinterest.com/pin/123456/")
        assertEquals("Sample Reel", vidTitle)
        assertEquals(1, vidItems.size)
        assertEquals("https://v1.pinimg.com/videos/mc/720p/test.mp4", vidItems[0].url)
        assertTrue(vidItems[0].isDirect)

        val imgPin = Json.parseToJsonElement(
            """
            {
              "id": "654321",
              "grid_title": "Design Poster",
              "images": {
                "orig": {"url": "https://i.pinimg.com/originals/ab/cd/ef/poster.jpg", "width": 1000, "height": 1500}
              }
            }
            """.trimIndent()
        ).jsonObject
        val (imgTitle, imgItems) = HostResolvers.extractPinterestItemsFromPinData(imgPin, "https://www.pinterest.com/pin/654321/")
        assertEquals("Design Poster", imgTitle)
        assertEquals(1, imgItems.size)
        assertEquals("https://i.pinimg.com/originals/ab/cd/ef/poster.jpg", imgItems[0].url)
        assertTrue(imgItems[0].isDirect)
    }

    @Test
    fun appUpdater_parseManifestJson_readsOtaMetadata() {
        val parsed = AppUpdater.parseManifestJson(
            """
            {
              "versionCode": 2,
              "versionName": "1.0.1",
              "apkUrl": "https://github.com/Nullscope12/AnyLink/releases/latest/download/AnyLink-Android-arm64.apk",
              "sha256": "abc123",
              "apks": {
                "arm64-v8a": {
                  "url": "https://github.com/Nullscope12/AnyLink/releases/latest/download/AnyLink-Android-arm64.apk",
                  "sha256": "sha_arm64"
                },
                "armeabi-v7a": {
                  "url": "https://github.com/Nullscope12/AnyLink/releases/latest/download/AnyLink-Android-armv7.apk",
                  "sha256": "sha_armv7",
                  "mirrors": ["https://cdn.example.com/v1.0.1/AnyLink-Android-armv7.apk"]
                }
              },
              "notes": "Smaller split APKs and TeraBox VOD streaming fix"
            }
            """.trimIndent(),
            supportedAbis = listOf("armeabi-v7a"),
        )
        assertEquals(2, parsed?.versionCode)
        assertEquals("1.0.1", parsed?.versionName)
        assertEquals("https://github.com/Nullscope12/AnyLink/releases/latest/download/AnyLink-Android-armv7.apk", parsed?.apkUrl)
        assertEquals("sha_armv7", parsed?.sha256)
        assertEquals(listOf("https://cdn.example.com/v1.0.1/AnyLink-Android-armv7.apk"), parsed?.mirrorUrls)
    }

    @Test
    fun appUpdater_downloadApkInternal_usesTurboParallelRangesAndVerifiesSha() {
        val payload = Random(42).nextBytes(2_500_000)
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(it) }

        val srv = ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val serverThread = thread {
            while (!srv.isClosed) {
                val sock = runCatching { srv.accept() }.getOrNull() ?: break
                thread {
                    sock.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        var rangeHeader: String? = null
                        while (true) {
                            val line = reader.readLine()
                            if (line.isNullOrEmpty()) break
                            if (line.startsWith("Range:", ignoreCase = true)) {
                                rangeHeader = line.substringAfter(':').trim()
                            }
                        }
                        val out = s.getOutputStream()
                        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                            val spec = rangeHeader.removePrefix("bytes=").split("-")
                            val start = spec[0].toInt()
                            val end = minOf(spec.getOrNull(1)?.toIntOrNull() ?: (payload.size - 1), payload.size - 1)
                            val len = end - start + 1
                            out.write(
                                ("HTTP/1.1 206 Partial Content\r\n" +
                                    "Accept-Ranges: bytes\r\n" +
                                    "Content-Range: bytes $start-$end/${payload.size}\r\n" +
                                    "Content-Length: $len\r\n\r\n").toByteArray()
                            )
                            out.write(payload, start, len)
                        } else {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\n\r\n".toByteArray())
                            out.write(payload)
                        }
                        out.flush()
                    }
                }
            }
        }

        val tmpFile = File.createTempFile("anylink_ota_test", ".apk")
        try {
            runBlocking {
                AppUpdater.downloadApkInternal(
                    rawUrl = "http://127.0.0.1:${srv.localPort}/AnyLink.apk",
                    destFile = tmpFile,
                    expectedSha256 = expectedSha,
                    turboThreads = 8,
                )
            }
            assertArrayEquals(payload, tmpFile.readBytes())
        } finally {
            tmpFile.delete()
            runCatching { srv.close() }
            serverThread.join(1000)
        }
    }

    @Test
    fun terabox_extractTokens_handlesPercentCssAndSignKeys() {
        val fakeHtml = """
            <html><style>.wrap{width:100%;}</style>
            <script>
            var s = decodeURIComponent("fn%28%22BED00F2FF227E159F1F82FC110092B55%22%29");
            var meta = {"sign1":"abc123","sign3":"secretKey","timestamp":"1760000000","uk":"998877","shareid":"112233"};
            // ?dp-logid=4455667788990011&x=1
            </script></html>
        """.trimIndent()
        val (jsToken, logid, meta) = HostResolvers.extractTeraBoxTokens(fakeHtml)
        assertEquals("BED00F2FF227E159F1F82FC110092B55", jsToken)
        assertEquals("4455667788990011", logid)
        assertEquals("1760000000", meta["timestamp"])
        assertEquals("998877", meta["uk"])
        assertEquals("112233", meta["shareid"])
        assertEquals(HostResolvers.rc4SignDownload("secretKey", "abc123"), meta["sign"])
    }

    @Test
    fun terabox_hlsProxy_expandsTsSizeRange() {
        val expanded = TeraBoxHlsProxy.expandFullTsRangeUrl(
            "https://dm.1024tera.com/share/video_0.ts?ts_size=2457600&range=0-65535&len=65536"
        )
        assertTrue("range=0-2457599" in expanded)
        assertTrue("len=2457600" in expanded)
    }

    @Test
    fun terabox_hlsProxy_segmentUniqueKeyPreservesDistinctChunks() {
        val chunkA = "https://dm.1024tera.com/share/video_1190_41_ts?range=0-411155&ts_size=8903304"
        val chunkB = "https://dm.1024tera.com/share/video_1190_41_ts?range=411156-851000&ts_size=8903304"
        val keyA = TeraBoxHlsProxy.segmentUniqueKey(chunkA)
        val keyB = TeraBoxHlsProxy.segmentUniqueKey(chunkB)
        assertNotEquals(keyA, keyB)
        assertTrue("range=0-411155" in keyA || "0-411155" in keyA)
    }

    @Test
    fun xTwitter_parseFxTwitterJson_extractsSingleVideoAndFormats() {
        val fakeJson = """
            {
              "code": 200,
              "tweet": {
                "id": "1890011223344",
                "text": "Sample test video https://t.co/abcd1234",
                "author": {"screen_name": "anylink_dev"},
                "media": {
                  "videos": [
                    {
                      "id": "vid1",
                      "type": "video",
                      "duration": 42.5,
                      "thumbnail_url": "https://pbs.twimg.com/thumb.jpg",
                      "variants": [
                        {"content_type": "video/mp4", "bitrate": 832000, "url": "https://video.twimg.com/ext_tw_video/1/pu/vid/avc1/640x360/low.mp4"},
                        {"content_type": "video/mp4", "bitrate": 2176000, "url": "https://video.twimg.com/ext_tw_video/1/pu/vid/avc1/1280x720/hd.mp4"},
                        {"content_type": "application/x-mpegURL", "url": "https://video.twimg.com/ext_tw_video/1/pu/pl/master.m3u8"}
                      ]
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val res = HostResolvers.parseFxTwitterJson(fakeJson, "https://x.com/anylink_dev/status/1890011223344")
        assertNotNull(res)
        assertEquals("https://video.twimg.com/ext_tw_video/1/pu/vid/avc1/1280x720/hd.mp4", res!!.url)
        assertEquals("https://video.twimg.com/ext_tw_video/1/pu/pl/master.m3u8", res.alternateStreamUrl)
        assertEquals(2, res.formats.size)
        assertEquals("720p", res.formats.first().label)
        assertTrue(res.supportsResume)
        assertEquals("x", res.extractor)
    }

    @Test
    fun xTwitter_parseFxTwitterJson_extractsMultiMediaPlaylist() {
        val fakeJson = """
            {
              "code": 200,
              "tweet": {
                "id": "1890099887766",
                "text": "Multi clip post",
                "author": {"screen_name": "tester"},
                "media": {
                  "all": [
                    {
                      "id": "m1",
                      "type": "video",
                      "url": "https://video.twimg.com/vid1.mp4",
                      "variants": [{"content_type": "video/mp4", "bitrate": 1500000, "url": "https://video.twimg.com/vid1.mp4"}]
                    },
                    {
                      "id": "m2",
                      "type": "photo",
                      "url": "https://pbs.twimg.com/media/pic2.jpg"
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val res = HostResolvers.parseFxTwitterJson(fakeJson, "https://x.com/tester/status/1890099887766")
        assertNotNull(res)
        assertTrue(res!!.isPlaylist)
        assertEquals(2, res.playlistEntries.size)
        assertEquals("https://video.twimg.com/vid1.mp4", res.playlistEntries[0].url)
        assertEquals("https://pbs.twimg.com/media/pic2.jpg", res.playlistEntries[1].url)
    }

    @Test
    fun appSettings_defaultsUse5ConcurrentAnd16TurboStreams() {
        val defaults = AppSettings()
        assertEquals(5, defaults.maxConcurrent)
        assertEquals(16, defaults.turboThreads)
        assertTrue(defaults.autoUpdateEngine)
    }

    @Test
    fun linkEngine_versionCompareAndZipIntegrityCheck() {
        assertTrue(LinkEngine.compareYtDlpVersions("2026.12.18.232715", "2025.11.12") > 0)
        assertTrue(LinkEngine.compareYtDlpVersions("2026.12.12", "2026.12.18.232715") < 0)
        assertEquals(0, LinkEngine.compareYtDlpVersions("2026.12.18", "2026.12.18"))

        val badFile = File.createTempFile("bad_ytdlp", ".zip")
        try {
            badFile.writeBytes(ByteArray(600_000) { 0x41 })
            assertFalse(LinkEngine.isYtDlpZipHealthy(badFile))
        } finally {
            badFile.delete()
        }

        val bundled = File("src/main/res/raw/ytdlp")
        if (bundled.exists()) {
            assertTrue(LinkEngine.isYtDlpZipHealthy(bundled))
            assertEquals("2026.12.22.232701", LinkEngine.readYtDlpZipVersion(bundled))

            // Truncated zipapp must fail integrity check even with valid shebang + PK header
            val trunc = File.createTempFile("trunc_ytdlp", ".zip")
            try {
                trunc.writeBytes(bundled.readBytes().copyOf(700_000))
                assertFalse(LinkEngine.isYtDlpZipHealthy(trunc))
            } finally {
                trunc.delete()
            }
        }
    }

    @Test
    fun totalSizeStabilizer_sumsMultiTrackAndIgnoresNoisyApprox() {
        // Multi-track YouTube video + audio must sum cleanly instead of shrinking on audio switch
        val yt = TotalSizeStabilizer(initialTotal = 0L, initialExact = false)
        yt.onDestination("/tmp/video.f399.mp4")
        val afterVideo = yt.onReportedTotal(240_000_000L, isApproximate = false)
        assertEquals(240_000_000L, afterVideo)
        // Approximate fragment line must never override known exact size
        assertEquals(240_000_000L, yt.onReportedTotal(180_000_000L, isApproximate = true))

        yt.onDestination("/tmp/audio.f140.m4a")
        val afterAudio = yt.onReportedTotal(3_500_000L, isApproximate = false)
        assertEquals(243_500_000L, afterAudio)

        val (dl, pct) = yt.computeDownloadedAndProgress(pctFromLine = 50f, diskBytes = 0L, prevDownloaded = 240_000_000L)
        assertEquals(241_750_000L, dl)
        assertTrue(pct > 99f && pct < 100f)

        // Noisy "~" HLS estimates must stabilize via median and never oscillate downward
        val hls = TotalSizeStabilizer()
        val s1 = hls.onReportedTotal(45_000_000L, isApproximate = true)
        val s2 = hls.onReportedTotal(62_000_000L, isApproximate = true)
        val s3 = hls.onReportedTotal(31_000_000L, isApproximate = true)
        val s4 = hls.onReportedTotal(46_000_000L, isApproximate = true)
        assertEquals(45_000_000L, s1)
        assertTrue(s2 >= s1)
        assertTrue(s3 >= s2)
        assertTrue(s4 >= s3)

        // Local remux locks total size cleanly
        val remux = TotalSizeStabilizer(initialTotal = 123_456_789L, initialExact = true, lockTotal = true)
        remux.onDestination("/tmp/other.ts")
        assertEquals(123_456_789L, remux.onReportedTotal(5_000_000L, isApproximate = false))
    }

    @Test
    fun slidingSpeedTracker_smoothsBurstSpikesAndHoldsShortPauses() {
        val tracker = SlidingSpeedTracker()
        val base = 1_000_000_000L
        val r0 = tracker.sample(0L, nowNs = base, reportedBps = 5_000_000.0)
        assertEquals(5_000_000.0, r0, 1.0)

        val r1 = tracker.sample(5_000_000L, nowNs = base + 1_000_000_000L, reportedBps = 5_000_000.0)
        assertTrue(r1 in 4_500_000.0..5_500_000.0)

        // Sudden huge single-sample spike must be damped heavily
        val rSpike = tracker.sample(10_000_000L, nowNs = base + 2_000_000_000L, reportedBps = 50_000_000.0)
        assertTrue("Expected spike damped (<10 MB/s) but got $rSpike", rSpike < 10_000_000.0)

        // Short <1s pause must hold speed rather than dropping to 0
        val rPause = tracker.sample(10_000_000L, nowNs = base + 2_500_000_000L, reportedBps = 0.0)
        assertTrue("Expected held speed (>3 MB/s) but got $rPause", rPause > 3_000_000.0)
    }

    @Test
    fun linkEngine_isYouTubeVideoUrl_matchesSingleVideosOnly() {
        assertTrue(LinkEngine.isYouTubeVideoUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(LinkEngine.isYouTubeVideoUrl("https://youtu.be/dQw4w9WgXcQ"))
        assertTrue(LinkEngine.isYouTubeVideoUrl("https://www.youtube.com/shorts/abc123XYZ"))
        assertTrue(LinkEngine.isYouTubeVideoUrl("https://www.youtube.com/live/xyz789"))
        assertFalse(LinkEngine.isYouTubeVideoUrl("https://www.youtube.com/playlist?list=PL12345"))
        assertFalse(LinkEngine.isYouTubeVideoUrl("https://www.instagram.com/reel/Cxyz123/"))
    }

    @Test
    fun megaEngine_parseUrlsAndSpecs_supportsNewLegacyAndSubfolders() {
        val fNew = MegaEngine.parseMegaUrl("https://mega.nz/file/AbCd1234#KeyPart_5678-xyz")
        assertTrue(fNew is MegaEngine.MegaLink.FileShare)
        assertEquals("AbCd1234", (fNew as MegaEngine.MegaLink.FileShare).fileHandle)
        assertEquals("KeyPart_5678-xyz", fNew.keyB64)

        val fOld = MegaEngine.parseMegaUrl("https://mega.co.nz/#!OldHandle!OldKey_123")
        assertTrue(fOld is MegaEngine.MegaLink.FileShare)
        assertEquals("OldHandle", (fOld as MegaEngine.MegaLink.FileShare).fileHandle)

        val dir = MegaEngine.parseMegaUrl("https://mega.nz/folder/RootDir#MasterKey_123")
        assertTrue(dir is MegaEngine.MegaLink.FolderShare)
        assertEquals("RootDir", (dir as MegaEngine.MegaLink.FolderShare).folderHandle)
        assertEquals(null, dir.targetNodeHandle)

        val sub = MegaEngine.parseMegaUrl("https://mega.nz/folder/RootDir#MasterKey_123/folder/SubNode")
        assertTrue(sub is MegaEngine.MegaLink.FolderShare)
        assertEquals("SubNode", (sub as MegaEngine.MegaLink.FolderShare).targetNodeHandle)
        assertFalse(sub.targetIsFile)

        val nestedFile = MegaEngine.parseMegaUrl("https://mega.nz/folder/RootDir#MasterKey_123/file/FileNode")
        assertTrue(nestedFile is MegaEngine.MegaLink.FolderShare)
        assertEquals("FileNode", (nestedFile as MegaEngine.MegaLink.FolderShare).targetNodeHandle)
        assertTrue(nestedFile.targetIsFile)

        val legacyDir = MegaEngine.parseMegaUrl("https://mega.nz/#F!DirId!DirKey")
        assertTrue(legacyDir is MegaEngine.MegaLink.FolderShare)
        assertEquals("DirId", (legacyDir as MegaEngine.MegaLink.FolderShare).folderHandle)

        val rawKey32 = ByteArray(32) { it.toByte() }
        val encodedNode = MegaEngine.encodeFolderNodeSpec("RootDir", "Node1", MegaEngine.base64UrlEncode(rawKey32))
        val parsedSpec = MegaEngine.parseMegaSpec(encodedNode)
        assertNotNull(parsedSpec)
        assertTrue(parsedSpec!!.isFolderNode)
        assertEquals("RootDir", parsedSpec.primaryHandle)
        assertEquals("Node1", parsedSpec.nodeHandle)
        assertArrayEquals(rawKey32, parsedSpec.keyBytes)
    }

    @Test
    fun megaEngine_cryptoRoundTrip_decryptsAttrsNodeKeyAndMidBlockResume() {
        val masterKey = ByteArray(16) { (it * 3 + 1).toByte() }
        val fileKey32 = ByteArray(32) { (it * 7 + 5).toByte() }
        val (aesKey, nonce) = MegaEngine.unpackFileKey(fileKey32)

        // Encrypt node key with AES-ECB under masterKey, verify decryptNodeKey recovers it exactly
        val ecb = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(masterKey, "AES"))
        val encNodeKey = ecb.doFinal(fileKey32)
        assertArrayEquals(fileKey32, MegaEngine.decryptNodeKey(encNodeKey, masterKey))

        // Encrypt MEGA{"n":"Season 1 Ep 02.mp4"} padded to 16-byte block with AES-CBC zero IV
        val rawAttr = """MEGA{"n":"Season 1 Ep 02.mp4"}""".toByteArray(Charsets.UTF_8)
        val paddedLen = ((rawAttr.size + 15) / 16) * 16
        val paddedAttr = rawAttr.copyOf(paddedLen)
        val cbc = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding")
        cbc.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(aesKey, "AES"), javax.crypto.spec.IvParameterSpec(ByteArray(16)))
        val encAttr = cbc.doFinal(paddedAttr)
        assertEquals("Season 1 Ep 02.mp4", MegaEngine.decryptAttributes(encAttr, aesKey))

        // Encrypt 128-byte payload and verify CTR decryption matches at offset 0, block-aligned 16, and mid-block 37
        val plain = ByteArray(128) { (it xor 0x5A).toByte() }
        val encCipher = MegaEngine.createCtrCipher(aesKey, nonce, 0L)
        val ciphertext = encCipher.doFinal(plain)
        assertArrayEquals(plain, MegaEngine.createCtrCipher(aesKey, nonce, 0L).doFinal(ciphertext))
        assertArrayEquals(
            plain.copyOfRange(16, plain.size),
            MegaEngine.createCtrCipher(aesKey, nonce, 16L).doFinal(ciphertext.copyOfRange(16, ciphertext.size)),
        )
        assertArrayEquals(
            plain.copyOfRange(37, plain.size),
            MegaEngine.createCtrCipher(aesKey, nonce, 37L).doFinal(ciphertext.copyOfRange(37, ciphertext.size)),
        )
    }

    @Test
    fun rewriteShareUrl_rewritesTmpFilesLink() {
        assertEquals(
            "https://tmpfiles.org/dl/12345/sample.mp4",
            HostResolvers.rewriteShareUrl("https://tmpfiles.org/12345/sample.mp4"),
        )
    }

    @Test
    fun gofile_computeWebsiteToken_matchesExpectedSha256Formula() {
        val ua = "TestUA/1.0"
        val token = "tok123"
        val epoch = 14400L * 100L // timeSlot = 100
        val salt = "12af056dacea0b"
        val expectedRaw = "$ua::en-US::$token::100::$salt"
        val expectedHex = MessageDigest.getInstance("SHA-256")
            .digest(expectedRaw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals(expectedHex, HostResolvers.computeGofileWebsiteToken(ua, token, epoch, salt))
    }

    @Test
    fun naturalSortKey_ordersEpisodesNumerically() {
        val names = listOf("Ep 10.mp4", "Ep 2.mp4", "Ep 1.mp4", "Ep 20.mp4")
        val sorted = names.sortedBy { HostResolvers.naturalSortKey(it) }
        assertEquals(listOf("Ep 1.mp4", "Ep 2.mp4", "Ep 10.mp4", "Ep 20.mp4"), sorted)
    }

    @Test
    fun hostResolvers_classifyStreamPayload_detectsHlsDashHtmlAndMedia() {
        assertEquals(
            HostResolvers.StreamKind.HLS,
            HostResolvers.classifyStreamPayload(
                url = "https://cdn.example.com/play/token123",
                contentType = "application/octet-stream",
                sampleBytes = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray(),
            ),
        )
        assertEquals(
            HostResolvers.StreamKind.DASH,
            HostResolvers.classifyStreamPayload(
                url = "https://cdn.example.com/stream/abc",
                contentType = "text/plain",
                sampleBytes = """<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011"></MPD>""".toByteArray(),
            ),
        )
        // Misleading .mp4 URL serving an HTML challenge/error page must be flagged as HTML
        assertEquals(
            HostResolvers.StreamKind.HTML,
            HostResolvers.classifyStreamPayload(
                url = "https://cdn.example.com/video.mp4",
                contentType = "video/mp4",
                sampleBytes = "<!DOCTYPE html><html><body>Access denied</body></html>".toByteArray(),
            ),
        )
        val mp4Sample = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
        assertEquals(
            HostResolvers.StreamKind.MEDIA,
            HostResolvers.classifyStreamPayload("https://cdn.example.com/stream", "application/octet-stream", mp4Sample),
        )
        val tsSample = ByteArray(192)
        tsSample[0] = 0x47
        tsSample[188] = 0x47
        assertEquals(
            HostResolvers.StreamKind.MEDIA,
            HostResolvers.classifyStreamPayload("https://cdn.example.com/chunk", "application/octet-stream", tsSample),
        )
    }

    @Test
    fun hostResolvers_withOriginIfNeeded_derivesOriginFromReferer() {
        val h1 = HostResolvers.withOriginIfNeeded(mapOf("Referer" to "https://player.example.com/embed/123"))
        assertEquals("https://player.example.com", h1["Origin"])
        assertNotNull(h1["User-Agent"])

        val h2 = HostResolvers.withOriginIfNeeded(
            mapOf("Referer" to "http://cdn.example.com:8080/watch", "Origin" to "https://keep.me")
        )
        assertEquals("https://keep.me", h2["Origin"])
    }

    @Test
    fun hostResolvers_inspectStreamUrl_detectsExtensionlessHlsAndHtmlOverLoopback() {
        val srv = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val t = thread {
            repeat(2) {
                val sock = runCatching { srv.accept() }.getOrNull() ?: return@thread
                sock.use { s ->
                    val reader = s.getInputStream().bufferedReader()
                    val line = reader.readLine().orEmpty()
                    while (true) {
                        val h = reader.readLine()
                        if (h.isNullOrEmpty()) break
                    }
                    val out = s.getOutputStream()
                    if ("/hls-token" in line) {
                        val body = "#EXTM3U\n#EXT-X-TARGETDURATION:10\nseg0.ts\n".toByteArray()
                        out.write("HTTP/1.1 206 Partial Content\r\nContent-Type: application/octet-stream\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(body)
                    } else {
                        val body = "<!doctype html><html><body>Player Page</body></html>".toByteArray()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(body)
                    }
                    out.flush()
                }
            }
        }
        try {
            val hlsInsp = HostResolvers.inspectStreamUrl("http://127.0.0.1:${srv.localPort}/hls-token")
            assertEquals(HostResolvers.StreamKind.HLS, hlsInsp.kind)
            val htmlInsp = HostResolvers.inspectStreamUrl("http://127.0.0.1:${srv.localPort}/fake-stream.mp4")
            assertEquals(HostResolvers.StreamKind.HTML, htmlInsp.kind)
        } finally {
            runCatching { srv.close() }
            t.join(1000)
        }
    }

    @Test
    fun siteVideoScanner_filtersAssetsAndScoresMasterHlsHighest() {
        assertTrue(SiteVideoScanner.isSkippableAssetOrSegment("https://cdn.site.com/app.js"))
        assertTrue(SiteVideoScanner.isSkippableAssetOrSegment("https://cdn.site.com/seg_001.ts"))
        assertTrue(SiteVideoScanner.isSkippableAssetOrSegment("https://ads.site.com/preroll.mp4"))
        assertFalse(SiteVideoScanner.looksLikeMediaStreamUrl("https://my-api.workers.dev/config").first)
        val (matchedHls, isManifest) = SiteVideoScanner.looksLikeMediaStreamUrl("https://stream.site.com/hls/abc123")
        assertTrue(matchedHls && isManifest)

        val previewMp4 = ScannedMedia("https://cdn.site.com/trailer_preview.mp4", "Preview", false, "video/mp4", isDirectDownload = true)
        val directMp4 = ScannedMedia("https://cdn.site.com/movie_1080p.mp4", "Movie", false, "video/mp4", isDirectDownload = true)
        val masterHls = ScannedMedia("https://cdn.site.com/hls/master.m3u8", "Master", true, "application/x-mpegURL", isDirectDownload = false)
        assertTrue(SiteVideoScanner.scoreScannedMedia(masterHls) > SiteVideoScanner.scoreScannedMedia(directMp4))
        assertTrue(SiteVideoScanner.scoreScannedMedia(directMp4) > SiteVideoScanner.scoreScannedMedia(previewMp4))
    }

    @Test
    fun downloadStats_optimalTurboThreadsAndStepDown() {
        assertEquals(1, optimalTurboThreads("https://cdn.example.com/tiny.zip", 200_000L, 16))
        assertEquals(2, optimalTurboThreads("https://cdn.example.com/small.mp4", 1_500_000L, 16))
        assertEquals(6, optimalTurboThreads("https://gofile.io/d/abc/big.mkv", 500_000_000L, 16))
        assertEquals(6, optimalTurboThreads("https://mediafire.com/file/big.zip", 500_000_000L, 16))
        assertEquals(4, optimalTurboThreads("https://pixeldrain.dev/api/file/s2yKTpXS?download", 4_000_000_000L, 16))
        assertEquals(16, optimalTurboThreads("https://fastcdn.example.com/movie.mkv", 200_000_000L, 16))
        assertEquals(8, stepDownTurboThreads(16))
        assertEquals(4, stepDownTurboThreads(8))
        assertEquals(2, stepDownTurboThreads(4))
        assertEquals(1, stepDownTurboThreads(2))
    }

    @Test
    fun pixeldrainMirrors_rewritePreservesDevHostAndMatchesDomains() {
        assertTrue(HostResolvers.isPixeldrainHost("pixeldrain.dev"))
        assertTrue(HostResolvers.isPixeldrainHost("pixeldrain.net"))
        assertTrue(HostResolvers.isPixeldrainHost("pixeldrain.com"))
        assertFalse(HostResolvers.isPixeldrainHost("notpixeldrain.dev"))
        assertEquals(
            "https://pixeldrain.dev/api/file/s2yKTpXS?download",
            HostResolvers.rewriteShareUrl("https://pixeldrain.dev/u/s2yKTpXS"),
        )
    }

    @Test
    fun cinejoy_parseCineJoyRoute_handlesMovieAndTvUrls() {
        val m = HostResolvers.parseCineJoyRoute("https://cinejoy.stream/stream/movie/1300968")
        assertNotNull(m)
        assertEquals("movie", m!!.first)
        assertEquals("1300968", m.second)
        assertEquals(null, m.third)

        val tv = HostResolvers.parseCineJoyRoute("https://cinejoy.stream/stream/tv-show/94605/season/2/episode/3")
        assertNotNull(tv)
        assertEquals("tv", tv!!.first)
        assertEquals("94605", tv.second)
        assertEquals(2 to 3, tv.third)

        assertEquals(null, HostResolvers.parseCineJoyRoute("https://example.com/stream/movie/123"))
    }

    @Test
    fun instagram_shortcodeAndPolarisJson_parseReelAndCarousel() {
        assertEquals("2913440072144448240", HostResolvers.instagramShortcodeToPk("Chunk8-jurw"))
        assertEquals(null, HostResolvers.instagramShortcodeToPk("bad!code"))

        val reelJson = """
            {
              "data": {
                "xig_polaris_media": {
                  "code": "Chunk8-jurw",
                  "if_not_gated_logged_out": {
                    "__typename": "XIGPolarisVideoMedia",
                    "code": "Chunk8-jurw",
                    "caption": {"text": "Sample IG Reel\n#hashtag"},
                    "video_versions": [
                      {"type": 103, "width": 540, "height": 960, "url": "https://cdn.example.com/low.mp4"},
                      {"type": 101, "width": 1080, "height": 1920, "url": "https://cdn.example.com/hd.mp4"}
                    ],
                    "image_versions2": {"candidates": [{"width": 1080, "height": 1920, "url": "https://cdn.example.com/thumb.jpg"}]}
                  }
                }
              }
            }
        """.trimIndent()
        val parsedReel = HostResolvers.parseInstagramPolarisJson(reelJson, "https://www.instagram.com/reel/Chunk8-jurw/")
        assertNotNull(parsedReel)
        assertEquals("https://cdn.example.com/hd.mp4", parsedReel!!.url)
        assertEquals("instagram", parsedReel.extractor)
        assertEquals("Sample IG Reel", parsedReel.title)
        assertFalse(parsedReel.isPlaylist)

        val carJson = """
            {
              "data": {
                "xig_polaris_media": {
                  "code": "BQ0eAlwhDrw",
                  "if_not_gated_logged_out": {
                    "caption": {"text": "Carousel Post"},
                    "carousel_media": [
                      {"pk": "1", "video_versions": [{"width": 720, "height": 720, "url": "https://cdn.example.com/1.mp4"}]},
                      {"pk": "2", "image_versions2": {"candidates": [{"width": 1080, "height": 1080, "url": "https://cdn.example.com/2.jpg"}]}}
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        val parsedCar = HostResolvers.parseInstagramPolarisJson(carJson, "https://www.instagram.com/p/BQ0eAlwhDrw/")
        assertNotNull(parsedCar)
        assertTrue(parsedCar!!.isPlaylist)
        assertEquals(2, parsedCar.playlistEntries.size)
        assertEquals("https://cdn.example.com/1.mp4", parsedCar.playlistEntries[0].url)
        assertEquals("https://cdn.example.com/2.jpg", parsedCar.playlistEntries[1].url)
    }

    @Test
    fun cloudHostResolver_decodeGreenMotorsUrl_unwrapsDoubleB64Rot13Json() {
        val target = "https://hubcloud.mov/drive/lqullftrgurg5uz"
        val b64Url = java.util.Base64.getEncoder().encodeToString(target.toByteArray(Charsets.UTF_8))
        val jsonPayload = """{"o":"$b64Url"}"""
        val s4 = java.util.Base64.getEncoder().encodeToString(jsonPayload.toByteArray(Charsets.UTF_8))
        val rot = buildString {
            for (ch in s4) {
                append(
                    when (ch) {
                        in 'a'..'m', in 'A'..'M' -> ch + 13
                        in 'n'..'z', in 'N'..'Z' -> ch - 13
                        else -> ch
                    }
                )
            }
        }
        val s2 = java.util.Base64.getEncoder().encodeToString(rot.toByteArray(Charsets.UTF_8))
        val s1 = java.util.Base64.getEncoder().encodeToString(s2.toByteArray(Charsets.UTF_8))
        val html = """<script>s('o','$s1',180*1000);</script>"""
        assertEquals(target, CloudHostResolver.decodeGreenMotorsUrl(html))
    }

    @Test
    fun cloudHostResolver_parseHubCloudServerLinks_filtersAdsAndPrioritizesFsl() {
        val html = """
            <html><body>
              <a href="https://t.me/fakechannel">Download Telegram</a>
              <a href="https://winexch.com/promo">Download Fast Server</a>
              <a href="https://hubcloud.mov/drive/zd/abc">Download [TBOX Server]</a>
              <a href="https://8f420fed.r2.cloudflarestorage.com/hub/movie.mkv">Download [FSL Server]</a>
              <a href="https://pixeldrain.dev/u/xyz999">Download [PixelServer]</a>
            </body></html>
        """.trimIndent()
        val parsed = CloudHostResolver.parseHubCloudServerLinks(html, "https://gamerxyt.com/hubcloud.php?id=1")
        assertEquals(3, parsed.size)
        assertEquals("FSL Server", parsed[0].label)
        assertTrue(parsed[0].isDirect)
        assertEquals("PixelServer", parsed[1].label)
        assertFalse(parsed[1].isDirect)
        assertEquals("TBOX Server", parsed[2].label)
        assertFalse(parsed[2].isDirect)
    }

    @Test
    fun cloudHostResolver_parseFourKHdHubCards_groupsQualitiesAndLinks() {
        val html = """
            <div class="file-title">Revenge.2017.2160p.WEB-DL.DV.HDR.HEVC.mkv</div>
            <div class="links">
              <a href="https://greenmotors.club/?id=aaa">Download HubCloud</a>
              <a href="https://greenmotors.club/?id=bbb">Download HubDrive</a>
            </div>
            <div class="file-title">Revenge.2017.1080p.BluRay.H.264.mkv</div>
            <div class="links">
              <a href="https://hubcloud.mov/drive/xyz123">Download HubCloud</a>
              <a href="https://t.me/noise">Join Telegram</a>
            </div>
        """.trimIndent()
        val cards = CloudHostResolver.parseFourKHdHubCards(html, "https://4khdhub.lol/revenge-movie-8866/")
        assertEquals(2, cards.size)
        assertTrue(cards[0].qualityFolder.startsWith("2160P DV HDR"))
        assertEquals(2, cards[0].links.size)
        assertTrue(cards[1].qualityFolder.startsWith("1080P H.264"))
        assertEquals(1, cards[1].links.size)
    }

    @Test
    fun cloudHostResolver_extractVidBoxSourcesAndInnerServers_parsesFluxAndCrate() {
        val pageHtml = """<div data-sources='[{"name":"Flux","url":"/boxed/wzr9x/1"},{"name":"Crate","url":"/boxed/vb/1"}]'></div>"""
        val sources = CloudHostResolver.extractVidBoxSources(pageHtml, "https://vidbox.cx/film/ymtgn3-the-nun-2018")
        assertEquals(2, sources.size)
        assertEquals("https://vidbox.cx/boxed/wzr9x/1", sources[0].url)
        assertEquals("https://vidbox.cx/boxed/vb/1", sources[1].url)

        val fluxHtml = """<script>var C={"u":"https:\/\/embedo.cc\/movie\/123"};</script>"""
        val fluxServers = CloudHostResolver.extractVidBoxInnerServers(fluxHtml, "Flux")
        assertEquals(1, fluxServers.size)
        assertEquals("https://embedo.cc/movie/123", fluxServers[0].url)

        val crateHtml = """
            <b>Alpha</b><b>Beta</b>
            <script>var C={"u":["https:\/\/vidcore.io\/e\/1","https:\/\/www.vidup.to\/e\/2"]};</script>
        """.trimIndent()
        val crateServers = CloudHostResolver.extractVidBoxInnerServers(crateHtml, "Crate")
        assertEquals(2, crateServers.size)
        assertEquals("https://vidcore.io/e/1", crateServers[0].url)
        assertEquals("https://www.vidup.to/e/2", crateServers[1].url)
    }

    @Test
    fun cloudHostResolver_canHandleAndIsEmbedPlayerHost() {
        assertTrue(CloudHostResolver.canHandle("https://hubcloud.mov/drive/sswz1cyxlvd1dwa"))
        assertTrue(CloudHostResolver.canHandle("https://pixeldrain.dev/u/s2yKTpXS"))
        assertTrue(CloudHostResolver.canHandle("https://4khdhub.lol/revenge-movie-8866/"))
        assertTrue(CloudHostResolver.canHandle("https://vidbox.cx/film/ymtgn3-the-nun-2018"))
        assertTrue(CloudHostResolver.canHandle("https://greenmotors.club/?id=abc"))
        assertTrue(CloudHostResolver.canHandle("https://hubdrive.blog/file/123"))
        assertFalse(CloudHostResolver.canHandle("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))

        assertTrue(CloudHostResolver.isEmbedPlayerHost("https://embedo.cc/movie/439079"))
        assertTrue(CloudHostResolver.isEmbedPlayerHost("https://vidcore.io/e/439079"))
        assertTrue(CloudHostResolver.isEmbedPlayerHost("https://www.vidy.st/movie/439079"))
        assertFalse(CloudHostResolver.isEmbedPlayerHost("https://vidbox.cx/film/ymtgn3-the-nun-2018"))
    }

    @Test
    fun cloudHostResolver_extractVidBoxSources_handlesDoubleQuotedEntities() {
        val html = """<div data-sources="[{&quot;name&quot;:&quot;Flux&quot;,&quot;url&quot;:&quot;/boxed/abc/1&quot;}]"></div>"""
        val sources = CloudHostResolver.extractVidBoxSources(html, "https://vidbox.cx/film/test")
        assertEquals(1, sources.size)
        assertEquals("https://vidbox.cx/boxed/abc/1", sources[0].url)
    }

    @Test
    fun cloudHostResolver_parseHubCloudServerLinks_prioritizesR2DevAndFsl() {
        val html = """
            <a href="https://pub-12345.r2.dev/movies/sample.mkv">Download [FSLv2]</a>
            <a href="https://hubcloud.mov/drive/zd/99">Download [TBOX Server]</a>
        """.trimIndent()
        val parsed = CloudHostResolver.parseHubCloudServerLinks(html, "https://gamerxyt.com/hubcloud.php?id=2")
        assertEquals(2, parsed.size)
        assertEquals("FSLv2", parsed[0].label)
        assertTrue(parsed[0].isDirect)
        assertFalse(parsed[1].isDirect)
    }

    @Test
    fun hostResolvers_extractBuzzheavierCandidates_handlesHtmxWindowOpenAndDlLinks() {
        val html = """
            <html><body>
              <button hx-get="/abc123/download">Download</button>
              <script>window.open("https://fuckingfast.co/dl/xyz_token_123");</script>
              <a href="/other/dl/456">Mirror</a>
              <meta http-equiv="refresh" content="0;url=/meta/dl/789">
            </body></html>
        """.trimIndent()
        val cands = HostResolvers.extractBuzzheavierCandidates(html, "https://fuckingfast.co/abc123#game.part01.rar")
        assertTrue("https://fuckingfast.co/abc123/download" in cands)
        assertTrue("https://fuckingfast.co/dl/xyz_token_123" in cands)
        assertTrue("https://fuckingfast.co/other/dl/456" in cands)
        assertTrue("https://fuckingfast.co/meta/dl/789" in cands)
    }

    @Test
    fun hostResolvers_probeDirectUrlSync_ignoresExtensionlessHlsAndHtmlOverLoopback() {
        val srv = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val t = thread {
            while (!srv.isClosed) {
                val sock = runCatching { srv.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val reader = s.getInputStream().bufferedReader()
                    val line = reader.readLine().orEmpty()
                    val isHead = line.startsWith("HEAD ")
                    while (true) {
                        val h = reader.readLine()
                        if (h.isNullOrEmpty()) break
                    }
                    val out = s.getOutputStream()
                    when {
                        "/hls-octet" in line -> {
                            val body = "#EXTM3U\n#EXT-X-VERSION:3\nseg0.ts\n".toByteArray()
                            if (isHead) {
                                out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            } else {
                                out.write("HTTP/1.1 206 Partial Content\r\nContent-Type: application/octet-stream\r\nContent-Range: bytes 0-${body.size - 1}/${body.size}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(body)
                            }
                        }
                        "/real-mp4" in line -> {
                            val body = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
                            if (isHead) {
                                out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            } else {
                                out.write("HTTP/1.1 206 Partial Content\r\nContent-Type: application/octet-stream\r\nContent-Range: bytes 0-${body.size - 1}/${body.size}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(body)
                            }
                        }
                    }
                    out.flush()
                }
            }
        }
        try {
            val hlsProbe = HostResolvers.probeDirectUrlSync("http://127.0.0.1:${srv.localPort}/hls-octet")
            assertEquals(null, hlsProbe)
            val mp4Probe = HostResolvers.probeDirectUrlSync("http://127.0.0.1:${srv.localPort}/real-mp4")
            assertNotNull(mp4Probe)
            assertEquals("direct", mp4Probe!!.kind)
            assertTrue(mp4Probe.supportsResume)
        } finally {
            runCatching { srv.close() }
            t.join(1000)
        }
    }
}
