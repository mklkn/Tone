package ru.gsmbridge.client

import android.app.Application
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.gsmbridge.shared.ResolvedTurnProfile
import ru.gsmbridge.shared.TransportProfile
import ru.gsmbridge.shared.TurnProbeResult
import ru.gsmbridge.shared.TurnProfile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProfilesAndTurnAutoTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        resetAllProfileState()
        ClientDb.switchDatabase(ctx, ClientDb.DEFAULT_DB_NAME)
        ctx.deleteDatabase(TMP_RESET_DB)
    }

    @After
    fun tearDown() {
        resetAllProfileState()
    }

    private fun resetAllProfileState() {
        val regSp = ctx.getSharedPreferences(REGISTRY_PREFS, Context.MODE_PRIVATE)
        val existing = ClientProfileMeta.decodeList(regSp.getString("profiles_json", null))

        // Close any active ClientDb instance pointing to gsm_client*.db before deleting DB files.
        ClientDb.switchDatabase(ctx, TMP_RESET_DB)

        ctx.deleteDatabase(ClientDb.DEFAULT_DB_NAME)
        for (meta in existing) {
            ctx.deleteDatabase(meta.dbFileName)
            ctx.getSharedPreferences("tone_profile_data_${meta.id}", Context.MODE_PRIVATE)
                .edit().clear().commit()
            ctx.deleteSharedPreferences("tone_profile_data_${meta.id}")
        }
        ctx.getSharedPreferences("tone_profile_data_default", Context.MODE_PRIVATE)
            .edit().clear().commit()

        regSp.edit().clear().commit()
        ctx.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE).edit().clear().commit()

        // Clear in-memory cached secrets in ClientPrefs companion.
        ClientPrefs(ctx).apply {
            cfApiToken = ""
            cfPhoneToken = ""
        }
    }

    private fun makeMeta(id: String, name: String, isCustomName: Boolean = false): ClientProfileMeta =
        ClientProfileMeta(
            id = id,
            name = name,
            isCustomName = isCustomName,
            dbFileName = if (id == "default") ClientDb.DEFAULT_DB_NAME else "gsm_client_p_$id.db",
            createdAtMs = 1_766_000_000_000L,
            updatedAtMs = 1_766_000_000_000L
        )

    private fun makeResolvedTurn(id: String, enabled: Boolean, priority: Int): ResolvedTurnProfile =
        ResolvedTurnProfile(
            profile = TurnProfile(
                id = id,
                name = id.uppercase(),
                url = "turns:$id.example.com:5349"
            ),
            enabled = enabled,
            priority = priority
        )

    private fun makeRichSnapshot(): ClientProfileSnapshot {
        val t1 = TurnProfile(
            id = "turn_eu",
            name = "EU Frankfurt",
            url = "turns:eu-turn.example.com:5349",
            user = "eu_user",
            pass = "SECRET_TURN_PASS_EU_9182",
            monthlyLimitGb = 50.5,
            resetDayOfMonth = 15
        )
        val t2 = TurnProfile(
            id = "turn_us",
            name = "US East",
            url = "turn:us-turn.example.com:3478?transport=tcp",
            user = "us_user",
            pass = "SECRET_TURN_PASS_US_7364",
            monthlyLimitGb = 25.0,
            resetDayOfMonth = 1
        )
        val cfProfile = TransportProfile(
            id = "cf",
            type = "cf",
            label = "Main CF",
            enabled = true,
            priority = 0,
            addr = "https://tone-relay.example.workers.dev",
            relayPhoneToken = "SECRET_CF_PHONE_TOK_5511",
            relayClientToken = "SECRET_CF_CLIENT_TOK_4422",
            e2eKey = "SECRET_CF_E2E_KEY_3333",
            turnOrder = listOf(TurnProfile.BUILT_IN_CF_ID, "turn_eu", "turn_us"),
            disabledTurnIds = setOf("turn_us"),
            autoTurnPriority = false
        )
        val vpsProfile = TransportProfile(
            id = "vps",
            type = "vps",
            label = "Backup VPS",
            enabled = true,
            priority = 1,
            addr = "wss://vps.example.com/ws",
            relayClientToken = "SECRET_VPS_TOKEN_6677",
            e2eKey = "SECRET_VPS_E2E_KEY_8899",
            autoTurnPriority = true
        )
        val mqttProfile = TransportProfile(
            id = "mqtt",
            type = "mqtt",
            enabled = true,
            priority = 2,
            e2eKey = "SECRET_MQTT_E2E_KEY_1122",
            mqttBrokerUrl = "wss://broker.example.com/mqtt",
            turnUrl = "turns:legacy-turn.example.com:5349",
            turnUser = "legacy_user",
            turnPass = "SECRET_LEGACY_TURN_PASS_0099",
            turnOrder = listOf("turn_eu", "turn_us"),
            autoTurnPriority = true
        )
        val p2pProfile = TransportProfile(
            id = "p2p",
            type = "p2p",
            enabled = false,
            priority = 3,
            addr = "100.64.10.2:8765",
            p2pPort = 8765,
            e2eKey = "SECRET_P2P_E2E_KEY_7788"
        )
        val secrets = ProfileSecrets(
            p2pToken = "SECRET_P2P_E2E_KEY_7788",
            mqttToken = "SECRET_MQTT_E2E_KEY_1122",
            cfClientToken = "SECRET_CF_CLIENT_TOK_4422",
            cfE2eKey = "SECRET_CF_E2E_KEY_3333",
            cfPhoneToken = "SECRET_CF_PHONE_TOK_5511",
            cfApiToken = "SECRET_CF_API_TOKEN_9900",
            vpsToken = "SECRET_VPS_TOKEN_6677",
            vpsE2eKey = "SECRET_VPS_E2E_KEY_8899",
            legacyTurnPass = "SECRET_LEGACY_TURN_PASS_0099",
            turnPasswords = mapOf(
                "turn_eu" to "SECRET_TURN_PASS_EU_9182",
                "turn_us" to "SECRET_TURN_PASS_US_7364"
            ),
            transportSecrets = mapOf(
                "cf" to TransportProfileSecret(
                    e2eKey = "SECRET_CF_E2E_KEY_3333",
                    relayClientToken = "SECRET_CF_CLIENT_TOK_4422",
                    relayPhoneToken = "SECRET_CF_PHONE_TOK_5511"
                ),
                "vps" to TransportProfileSecret(
                    e2eKey = "SECRET_VPS_E2E_KEY_8899",
                    relayClientToken = "SECRET_VPS_TOKEN_6677"
                ),
                "mqtt" to TransportProfileSecret(
                    e2eKey = "SECRET_MQTT_E2E_KEY_1122",
                    turnPass = "SECRET_LEGACY_TURN_PASS_0099"
                ),
                "p2p" to TransportProfileSecret(
                    e2eKey = "SECRET_P2P_E2E_KEY_7788"
                )
            )
        )
        return ClientProfileSnapshot(
            connectionMode = "cf",
            activeTransportProfileId = "cf",
            clientEnabled = true,
            autoPriorityEnabled = true,
            cfAccountId = "acc_1234567890",
            redmiAddr = "100.64.10.2:8765",
            cfWorkerUrl = "https://tone-relay.example.workers.dev",
            vpsUrl = "wss://vps.example.com/ws",
            mqttBrokerUrl = "wss://broker.example.com/mqtt",
            turnUrl = "turns:legacy-turn.example.com:5349",
            turnUser = "legacy_user",
            transportProfiles = listOf(cfProfile, vpsProfile, mqttProfile, p2pProfile),
            turnProfiles = listOf(t1, t2),
            defaultSimSlot = 1,
            routingMode = "phone_and_pc",
            callSoundEnabled = false,
            callVibrateEnabled = false,
            autoUpdateEnabled = false,
            themeMode = "dark",
            language = "en",
            serverChargeLimitEnabled = false,
            serverOemKillerDisabled = true,
            serverDeviceModel = "Redmi Note 8 Pro",
            secrets = secrets
        )
    }

    // =========================================================================
    // 1. TURN Auto-Priority ranking & TransportProfile autoTurnPriority flag
    // =========================================================================

    @Test
    fun turnAutoPriority_sortsHealthyEnabledByLowestRttAndPreservesDisabledSlots() {
        val resolved = listOf(
            makeResolvedTurn("t1", enabled = true, priority = 0),
            makeResolvedTurn("t_dis_mid", enabled = false, priority = 1),
            makeResolvedTurn("t2", enabled = true, priority = 2),
            makeResolvedTurn("t3", enabled = true, priority = 3),
            makeResolvedTurn("t_dis_end", enabled = false, priority = 4)
        )
        val probes = mapOf(
            "t1" to TurnProbeResult(ok = true, rttMs = 110L, detail = "ok"),
            "t_dis_mid" to TurnProbeResult(ok = true, rttMs = 5L, detail = "ok"),
            "t2" to TurnProbeResult(ok = true, rttMs = 30L, detail = "ok"),
            "t3" to TurnProbeResult(ok = true, rttMs = 65L, detail = "ok"),
            "t_dis_end" to TurnProbeResult(ok = true, rttMs = 1L, detail = "ok")
        )

        val ranked = TurnProfile.rankForAutoPriority(resolved, probes)
        assertEquals(listOf("t2", "t_dis_mid", "t3", "t1", "t_dis_end"), ranked)
    }

    @Test
    fun turnAutoPriority_applies20msHysteresisForCurrentPrimary() {
        val resolved = listOf(
            makeResolvedTurn("t1", enabled = true, priority = 0),
            makeResolvedTurn("t2", enabled = true, priority = 1),
            makeResolvedTurn("t3", enabled = true, priority = 2)
        )

        // Diff = 60 - 45 = 15 ms (< 20 ms) -> current #1 stays #1, rest sorted by RTT
        val probesWithinHysteresis = mapOf(
            "t1" to TurnProbeResult(ok = true, rttMs = 60L, detail = "ok"),
            "t2" to TurnProbeResult(ok = true, rttMs = 45L, detail = "ok"),
            "t3" to TurnProbeResult(ok = true, rttMs = 90L, detail = "ok")
        )
        assertEquals(
            listOf("t1", "t2", "t3"),
            TurnProfile.rankForAutoPriority(resolved, probesWithinHysteresis, hysteresisMs = 20L)
        )

        // Diff = 60 - 35 = 25 ms (>= 20 ms) -> switches #1 to t2
        val probesExceedHysteresis = mapOf(
            "t1" to TurnProbeResult(ok = true, rttMs = 60L, detail = "ok"),
            "t2" to TurnProbeResult(ok = true, rttMs = 35L, detail = "ok"),
            "t3" to TurnProbeResult(ok = true, rttMs = 90L, detail = "ok")
        )
        assertEquals(
            listOf("t2", "t1", "t3"),
            TurnProfile.rankForAutoPriority(resolved, probesExceedHysteresis, hysteresisMs = 20L)
        )
    }

    @Test
    fun turnAutoPriority_demotesExhaustedBelowHealthyAndFailedBelowExhausted() {
        val resolved = listOf(
            makeResolvedTurn("t_fail", enabled = true, priority = 0),
            makeResolvedTurn("t_exhausted", enabled = true, priority = 1),
            makeResolvedTurn("t_healthy", enabled = true, priority = 2)
        )
        val probes = mapOf(
            "t_fail" to TurnProbeResult(ok = false, rttMs = -1L, detail = "timeout"),
            "t_exhausted" to TurnProbeResult(ok = true, rttMs = 10L, detail = "ok"),
            "t_healthy" to TurnProbeResult(ok = true, rttMs = 120L, detail = "ok")
        )

        val ranked = TurnProfile.rankForAutoPriority(
            resolved = resolved,
            probes = probes,
            exhaustedIds = setOf("t_exhausted")
        )
        assertEquals(listOf("t_healthy", "t_exhausted", "t_fail"), ranked)
    }

    @Test
    fun transportProfile_autoTurnPriorityDefaultsTrueAndPreservesFalse() {
        val absentJson = JSONObject()
            .put("id", "cf")
            .put("type", "cf")
            .put("addr", "https://example.workers.dev")
        val decodedDefault = TransportProfile.fromJson(absentJson)
        assertNotNull(decodedDefault)
        assertTrue(decodedDefault!!.autoTurnPriority)

        val explicitFalse = decodedDefault.copy(autoTurnPriority = false)
        val encodedFalse = explicitFalse.toJson()
        assertTrue(encodedFalse.has("auto_turn_priority"))
        assertFalse(encodedFalse.getBoolean("auto_turn_priority"))

        val decodedFalse = TransportProfile.fromJson(encodedFalse)
        assertNotNull(decodedFalse)
        assertFalse(decodedFalse!!.autoTurnPriority)
    }

    // =========================================================================
    // 2. Profile naming & numbering (ProfileNameResolver)
    // =========================================================================

    @Test
    fun profileNameResolver_handlesSinglePairRemovalTrioGapAndDefaultOrImportedNames() {
        // 1) Single "Redmi Note 8 Pro" -> no #N
        val (after1, name1) = ProfileNameResolver.assignNameForNew(
            existing = emptyList(),
            desiredBase = "Redmi Note 8 Pro",
            fallback = "Профиль"
        )
        assertTrue(after1.isEmpty())
        assertEquals("Redmi Note 8 Pro", name1)
        val p1 = makeMeta("p1", name1)

        // 2) Adding 2nd "Redmi Note 8 Pro" -> existing becomes #1, new becomes #2
        val (after2, name2) = ProfileNameResolver.assignNameForNew(
            existing = listOf(p1),
            desiredBase = "Redmi Note 8 Pro",
            fallback = "Профиль"
        )
        assertEquals(listOf("Redmi Note 8 Pro #1"), after2.map { it.name })
        assertEquals("Redmi Note 8 Pro #2", name2)
        val p1Num = after2[0]
        val p2Num = makeMeta("p2", name2)

        // 3) Removing #1 from pair #1/#2 -> remaining #2 strips suffix back to base
        val afterRemove1FromPair = ProfileNameResolver.normalizeAfterRemovalOrRename(
            profiles = listOf(p2Num),
            affectedBase = p1Num.name
        )
        assertEquals(listOf("Redmi Note 8 Pro"), afterRemove1FromPair.map { it.name })

        // 4) Trio #1/#2/#3 -> removing #2 leaves #1 and #3 untouched, next gets smallest free (#2)
        val (after3, name3) = ProfileNameResolver.assignNameForNew(
            existing = listOf(p1Num, p2Num),
            desiredBase = "Redmi Note 8 Pro",
            fallback = "Профиль"
        )
        assertEquals(listOf("Redmi Note 8 Pro #1", "Redmi Note 8 Pro #2"), after3.map { it.name })
        assertEquals("Redmi Note 8 Pro #3", name3)
        val p3Num = makeMeta("p3", name3)

        val afterRemove2FromTrio = ProfileNameResolver.normalizeAfterRemovalOrRename(
            profiles = listOf(p1Num, p3Num),
            affectedBase = p2Num.name
        )
        assertEquals(listOf("Redmi Note 8 Pro #1", "Redmi Note 8 Pro #3"), afterRemove2FromTrio.map { it.name })

        val (afterReAdd, nameReAdd) = ProfileNameResolver.assignNameForNew(
            existing = afterRemove2FromTrio,
            desiredBase = "Redmi Note 8 Pro",
            fallback = "Профиль"
        )
        assertEquals(listOf("Redmi Note 8 Pro #1", "Redmi Note 8 Pro #3"), afterReAdd.map { it.name })
        assertEquals("Redmi Note 8 Pro #2", nameReAdd)

        // 5) Identical rules for default base "Профиль" and imported names
        for (base in listOf("Профиль", "Рабочий офис")) {
            val (_, first) = ProfileNameResolver.assignNameForNew(emptyList(), base, "Профиль")
            assertEquals(base, first)
            val (upd, second) = ProfileNameResolver.assignNameForNew(listOf(makeMeta("a", first)), base, "Профиль")
            assertEquals("$base #1", upd[0].name)
            assertEquals("$base #2", second)
            val norm = ProfileNameResolver.normalizeAfterRemovalOrRename(listOf(makeMeta("b", second)), upd[0].name)
            assertEquals(listOf(base), norm.map { it.name })
        }
    }

    // =========================================================================
    // 3. Export/Import Codec (ClientProfileCodec)
    // =========================================================================

    @Test
    fun codec_encryptedRoundTripHidesAllRawSecretsAndRestoresEveryField() {
        val original = makeRichSnapshot()
        val password = "StrongPassword#2026"

        val exportedJson = ClientProfileCodec.exportToJson(
            name = "Redmi Note 8 Pro",
            snapshot = original,
            appVersion = "1.1.2",
            appVersionCode = 27,
            includeSecrets = true,
            password = password
        )

        val root = JSONObject(exportedJson)
        assertEquals(ClientProfileCodec.FORMAT_ID, root.getString("format"))
        assertEquals("encrypted", root.getString("secrets_mode"))
        assertTrue(root.opt("secrets_enc") is JSONObject)

        // Zero raw secrets may appear anywhere in the exported JSON text.
        val rawSecrets = listOf(
            "SECRET_P2P_E2E_KEY_7788",
            "SECRET_MQTT_E2E_KEY_1122",
            "SECRET_CF_CLIENT_TOK_4422",
            "SECRET_CF_E2E_KEY_3333",
            "SECRET_CF_PHONE_TOK_5511",
            "SECRET_CF_API_TOKEN_9900",
            "SECRET_VPS_TOKEN_6677",
            "SECRET_VPS_E2E_KEY_8899",
            "SECRET_LEGACY_TURN_PASS_0099",
            "SECRET_TURN_PASS_EU_9182",
            "SECRET_TURN_PASS_US_7364"
        )
        for (secret in rawSecrets) {
            assertFalse("Raw secret leaked into exported JSON: $secret", exportedJson.contains(secret))
        }

        val decoded = ClientProfileCodec.decodeBytes(exportedJson.toByteArray(Charsets.UTF_8), password)
        assertTrue("Expected Ok, got $decoded", decoded is ClientProfileCodec.ImportResult.Ok)
        val ok = decoded as ClientProfileCodec.ImportResult.Ok
        assertEquals("Redmi Note 8 Pro", ok.importedName)
        assertTrue(ok.secretsIncluded)
        assertEquals(0, ok.sanitizedCount)
        assertEquals(original, ok.snapshot)
    }

    @Test
    fun codec_excludedSecretsExportStripsAllSecretsAndImportsCleanly() {
        val original = makeRichSnapshot()
        val exportedJson = ClientProfileCodec.exportToJson(
            name = "Shared Template",
            snapshot = original,
            appVersion = "1.1.2",
            appVersionCode = 27,
            includeSecrets = false,
            password = null
        )

        val root = JSONObject(exportedJson)
        assertEquals("excluded", root.getString("secrets_mode"))
        assertFalse(root.has("secrets_enc"))
        assertFalse(exportedJson.contains("SECRET_"))

        val decoded = ClientProfileCodec.decodeBytes(exportedJson.toByteArray(Charsets.UTF_8), password = null)
        assertTrue(decoded is ClientProfileCodec.ImportResult.Ok)
        val ok = decoded as ClientProfileCodec.ImportResult.Ok
        assertEquals("Shared Template", ok.importedName)
        assertFalse(ok.secretsIncluded)
        assertEquals(0, ok.sanitizedCount)
        assertTrue(ok.snapshot.secrets.isEmpty())
        assertTrue(ok.snapshot.turnProfiles.all { it.pass.isEmpty() })
        assertTrue(ok.snapshot.transportProfiles.all {
            it.e2eKey.isEmpty() && it.relayClientToken.isEmpty() && it.relayPhoneToken.isEmpty() && it.turnPass.isEmpty()
        })
        assertEquals(original.withoutSecrets(), ok.snapshot)
    }

    @Test
    fun codec_wrongPasswordAndMissingPasswordReturnExactErrors() {
        val exportedJson = ClientProfileCodec.exportToJson(
            name = "Encrypted",
            snapshot = makeRichSnapshot(),
            appVersion = "1.1.2",
            appVersionCode = 27,
            includeSecrets = true,
            password = "CorrectPassword1"
        )
        val bytes = exportedJson.toByteArray(Charsets.UTF_8)

        val wrongRes = ClientProfileCodec.decodeBytes(bytes, "WrongPassword99")
        assertTrue(wrongRes is ClientProfileCodec.ImportResult.Err)
        assertEquals(ClientProfileCodec.ImportError.WrongPassword, (wrongRes as ClientProfileCodec.ImportResult.Err).error)

        val missingRes = ClientProfileCodec.decodeBytes(bytes, null)
        assertTrue(missingRes is ClientProfileCodec.ImportResult.Err)
        assertEquals(ClientProfileCodec.ImportError.PasswordRequired, (missingRes as ClientProfileCodec.ImportResult.Err).error)
    }

    @Test
    fun codec_oldSchemaMigratesCleanlyInNewerTargetVersion() {
        val original = makeRichSnapshot()
        val exportedJson = ClientProfileCodec.exportToJson(
            name = "LegacyV1",
            snapshot = original,
            appVersion = "1.1.2",
            appVersionCode = 27,
            includeSecrets = true,
            password = "MigrationPass1"
        )
        val v1Root = JSONObject(exportedJson)
        assertEquals(1, v1Root.getInt("schema_version"))

        // migrateToCurrent must not mutate input and must preserve all fields for targetVersion = 2.
        val migrated = ClientProfileCodec.migrateToCurrent(v1Root, targetVersion = 2)
        assertEquals(1, v1Root.getInt("schema_version"))
        assertTrue(migrated.getInt("schema_version") in 1..2)
        assertEquals("LegacyV1", migrated.getJSONObject("profile").getString("name"))

        // Decoding a schema_version = 1 export against targetVersion = 2 succeeds cleanly.
        val decoded = ClientProfileCodec.decodeBytes(
            rawBytes = exportedJson.toByteArray(Charsets.UTF_8),
            password = "MigrationPass1",
            targetVersion = 2
        )
        assertTrue("Expected Ok, got $decoded", decoded is ClientProfileCodec.ImportResult.Ok)
        val ok = decoded as ClientProfileCodec.ImportResult.Ok
        assertEquals(original, ok.snapshot)
        assertEquals(0, ok.sanitizedCount)
    }

    @Test
    fun codec_newerFileWithExtraUnknownKeysImportsKnownV1FieldsAndUnsupportedMinSchemaFails() {
        val futureCompatible = JSONObject().apply {
            put("format", ClientProfileCodec.FORMAT_ID)
            put("schema_version", 2)
            put("min_supported_schema_version", 1)
            put("app_version", "2.0.0")
            put("secrets_mode", "excluded")
            put("future_root_flag", true)
            put("profile", JSONObject().apply {
                put("name", "FutureCompat")
                put("connection_mode", "vps")
                put("vps_url", "wss://future.example.com/ws")
                put("default_sim_slot", 2)
                put("theme_mode", "light")
                put("language", "ru")
                put("future_profile_object", JSONObject().put("nested", 42))
                put("transport_profiles", JSONArray().put(
                    JSONObject().apply {
                        put("id", "vps")
                        put("type", "vps")
                        put("addr", "wss://future.example.com/ws")
                        put("auto_turn_priority", false)
                        put("future_channel_metric", 999)
                    }
                ))
                put("turn_profiles", JSONArray().put(
                    JSONObject().apply {
                        put("id", "t_future")
                        put("name", "Future TURN")
                        put("url", "turns:future-turn.example.com:5349")
                        put("user", "u1")
                        put("monthly_limit_gb", 10.0)
                        put("reset_day_of_month", 5)
                        put("future_turn_region", "eu-central")
                    }
                ))
            })
        }

        val okRes = ClientProfileCodec.decodeBytes(
            futureCompatible.toString().toByteArray(Charsets.UTF_8),
            password = null,
            targetVersion = 1
        )
        assertTrue("Expected Ok, got $okRes", okRes is ClientProfileCodec.ImportResult.Ok)
        val ok = okRes as ClientProfileCodec.ImportResult.Ok
        assertEquals("FutureCompat", ok.importedName)
        assertEquals(0, ok.sanitizedCount)
        assertEquals("vps", ok.snapshot.connectionMode)
        assertEquals("wss://future.example.com/ws", ok.snapshot.vpsUrl)
        assertEquals(2, ok.snapshot.defaultSimSlot)
        assertEquals("light", ok.snapshot.themeMode)
        assertEquals("ru", ok.snapshot.language)
        assertEquals(1, ok.snapshot.transportProfiles.size)
        assertFalse(ok.snapshot.transportProfiles[0].autoTurnPriority)
        assertEquals(1, ok.snapshot.turnProfiles.size)
        assertEquals("Future TURN", ok.snapshot.turnProfiles[0].name)

        // Breaking future schema with min_supported_schema_version = 99 must fail with UnsupportedVersion.
        val unsupported = JSONObject().apply {
            put("format", ClientProfileCodec.FORMAT_ID)
            put("schema_version", 99)
            put("min_supported_schema_version", 99)
            put("app_version", "9.0.0")
            put("secrets_mode", "excluded")
            put("profile", JSONObject())
        }
        val errRes = ClientProfileCodec.decodeBytes(
            unsupported.toString().toByteArray(Charsets.UTF_8),
            password = null,
            targetVersion = 1
        )
        assertTrue(errRes is ClientProfileCodec.ImportResult.Err)
        val err = (errRes as ClientProfileCodec.ImportResult.Err).error
        assertEquals(ClientProfileCodec.ImportError.UnsupportedVersion("9.0.0", 99), err)
    }

    @Test
    fun codec_minimalProfileWithMissingFieldsUsesAllDefaults() {
        val minimal = """{"format":"tone-client-profile","schema_version":1,"profile":{}}"""
        val res = ClientProfileCodec.decodeBytes(minimal.toByteArray(Charsets.UTF_8), password = null)
        assertTrue("Expected Ok, got $res", res is ClientProfileCodec.ImportResult.Ok)
        val ok = res as ClientProfileCodec.ImportResult.Ok
        assertEquals("", ok.importedName)
        assertFalse(ok.secretsIncluded)
        assertEquals(0, ok.sanitizedCount)
        assertEquals(ClientProfileSnapshot.defaults(), ok.snapshot)
    }

    @Test
    fun codec_invalidTypesAndOutOfRangeFieldsAreSanitizedWhileValidSiblingsSurvive() {
        val payload = JSONObject().apply {
            put("format", ClientProfileCodec.FORMAT_ID)
            put("schema_version", 1)
            put("secrets_mode", "excluded")
            put("profile", JSONObject().apply {
                put("name", "SanitizedProfile")
                // Invalid / out-of-range fields
                put("default_sim_slot", "bad")
                put("theme_mode", 123)
                put("language", "xx")
                put("turn_url", "http://not-a-turn.example.com")
                // Valid sibling fields that must be preserved untouched
                put("connection_mode", "cf")
                put("cf_worker_url", "https://valid.example.workers.dev")
                put("routing_mode", "phone_and_pc")
                put("call_sound_enabled", false)
                put("turn_profiles", JSONArray().apply {
                    put(JSONObject().apply {
                        put("id", "t_valid_with_bad_quota")
                        put("name", "Good Host Bad Quota")
                        put("url", "turns:good-turn.example.com:5349")
                        put("user", "ok_user")
                        put("monthly_limit_gb", -5)
                        put("reset_day_of_month", 99)
                    })
                    put(JSONObject().apply {
                        put("id", "t_bad_url")
                        put("name", "Bad URL")
                        put("url", "http://invalid-scheme.example.com")
                    })
                })
            })
        }

        val res = ClientProfileCodec.decodeBytes(payload.toString().toByteArray(Charsets.UTF_8), password = null)
        assertTrue("Expected Ok, got $res", res is ClientProfileCodec.ImportResult.Ok)
        val ok = res as ClientProfileCodec.ImportResult.Ok
        assertTrue("Expected sanitizedCount > 0, got ${ok.sanitizedCount}", ok.sanitizedCount >= 7)

        val snap = ok.snapshot
        // Invalid fields reverted to defaults
        assertEquals(0, snap.defaultSimSlot)
        assertEquals("auto", snap.themeMode)
        assertEquals("", snap.language)
        assertEquals("", snap.turnUrl)

        // Valid siblings preserved
        assertEquals("cf", snap.connectionMode)
        assertEquals("https://valid.example.workers.dev", snap.cfWorkerUrl)
        assertEquals("phone_and_pc", snap.routingMode)
        assertFalse(snap.callSoundEnabled)

        // Valid TURN preserved with only its invalid quota/resetDay sanitized; bad-URL TURN dropped
        assertEquals(1, snap.turnProfiles.size)
        val keptTurn = snap.turnProfiles[0]
        assertEquals("t_valid_with_bad_quota", keptTurn.id)
        assertEquals("Good Host Bad Quota", keptTurn.name)
        assertEquals("turns:good-turn.example.com:5349", keptTurn.url)
        assertEquals("ok_user", keptTurn.user)
        assertEquals(0.0, keptTurn.monthlyLimitGb, 0.0001)
        assertEquals(0, keptTurn.resetDayOfMonth)
    }

    @Test
    fun codec_corruptForeignEmptyAndOversizedFilesReturnExactErrors() {
        val emptyRes = ClientProfileCodec.decodeBytes(ByteArray(0), null)
        assertEquals(
            ClientProfileCodec.ImportError.InvalidFile,
            (emptyRes as ClientProfileCodec.ImportResult.Err).error
        )

        val corruptRes = ClientProfileCodec.decodeBytes("{{{ not valid json".toByteArray(Charsets.UTF_8), null)
        assertEquals(
            ClientProfileCodec.ImportError.InvalidFile,
            (corruptRes as ClientProfileCodec.ImportResult.Err).error
        )

        val foreignRes = ClientProfileCodec.decodeBytes("""{"other_app":true,"data":123}""".toByteArray(Charsets.UTF_8), null)
        assertEquals(
            ClientProfileCodec.ImportError.InvalidFile,
            (foreignRes as ClientProfileCodec.ImportResult.Err).error
        )

        val oversized = ByteArray(ClientProfileCodec.MAX_FILE_BYTES + 1) { 'x'.code.toByte() }
        val bigRes = ClientProfileCodec.decodeBytes(oversized, null)
        assertEquals(
            ClientProfileCodec.ImportError.TooLarge,
            (bigRes as ClientProfileCodec.ImportResult.Err).error
        )
    }

    // =========================================================================
    // 4. ClientProfileManager (Robolectric end-to-end)
    // =========================================================================

    @Test
    fun manager_upgradeMigrationWrapsLegacyPrefsAndDbAsProfile1WithoutDataLoss() {
        val prefs = ClientPrefs(ctx)
        prefs.connectionMode = "cf"
        prefs.cfWorkerUrl = "https://legacy-worker.example.workers.dev"
        prefs.cfClientToken = "legacy-cf-client-tok"
        prefs.cfE2eKey = "legacy-cf-e2e-key"
        prefs.cfPhoneToken = "legacy-cf-phone-tok"
        prefs.cfApiToken = "legacy-cf-api-tok"
        prefs.defaultSimSlot = 1
        prefs.themeMode = "dark"
        prefs.language = "en"
        prefs.serverDeviceModel = "Redmi Note 8 Pro"
        prefs.saveTurnProfiles(
            listOf(
                TurnProfile(
                    id = "t_legacy",
                    name = "Legacy TURN",
                    url = "turns:legacy.example.com:5349",
                    user = "u_leg",
                    pass = "p_leg"
                )
            )
        )
        ClientDb.getInstance(ctx).upsertCall(
            JSONObject()
                .put("call_id", "legacy-call-1")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("remote_number", "+79991112233")
                .put("status", "ended")
                .put("started_at", 1_766_000_000_000L)
                .put("duration_sec", 42)
        )

        val meta = ClientProfileManager.ensureInitialized(ctx)
        assertEquals("default", meta.id)
        assertEquals("Redmi Note 8 Pro", meta.name)
        assertEquals(ClientDb.DEFAULT_DB_NAME, meta.dbFileName)
        assertEquals(1, ClientProfileManager.listProfiles(ctx).size)

        // Every legacy setting, token, TURN password, and SQLite row must remain intact.
        val afterPrefs = ClientPrefs(ctx)
        assertEquals("cf", afterPrefs.connectionMode)
        assertEquals("https://legacy-worker.example.workers.dev", afterPrefs.cfWorkerUrl)
        assertEquals("legacy-cf-client-tok", afterPrefs.cfClientToken)
        assertEquals("legacy-cf-e2e-key", afterPrefs.cfE2eKey)
        assertEquals("legacy-cf-phone-tok", afterPrefs.cfPhoneToken)
        assertEquals("legacy-cf-api-tok", afterPrefs.cfApiToken)
        assertEquals(1, afterPrefs.defaultSimSlot)
        assertEquals("dark", afterPrefs.themeMode)
        assertEquals("en", afterPrefs.language)
        assertEquals(1, afterPrefs.getTurnProfiles().size)
        assertEquals("p_leg", afterPrefs.getTurnProfiles()[0].pass)

        val calls = ClientDb.getInstance(ctx).listCallsFiltered()
        assertEquals(1, calls.size)
        assertEquals("legacy-call-1", calls[0].getString("call_id"))
    }

    @Test
    fun manager_perProfileSqliteDbAndSettingsAreCompletelyIsolated() {
        val prefs = ClientPrefs(ctx)
        prefs.connectionMode = "cf"
        prefs.cfWorkerUrl = "https://p1.example.workers.dev"
        prefs.cfClientToken = "p1-client-token"
        prefs.cfE2eKey = "p1-e2e-key"
        prefs.themeMode = "dark"

        val p1 = ClientProfileManager.ensureInitialized(ctx, "Профиль")
        ClientDb.getInstance(ctx).upsertCall(
            JSONObject()
                .put("call_id", "call-p1")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("remote_number", "+79990000001")
                .put("status", "ended")
                .put("started_at", 1_766_000_001_000L)
        )

        // Create empty Profile 2 -> settings must be defaults, DB must be empty & separate
        val out2 = ClientProfileManager.createEmptyProfile(ctx, "Профиль")
        val p2 = out2.meta
        assertTrue(out2.themeChanged)
        assertEquals("gsm_client_p_${p2.id}.db", p2.dbFileName)
        assertEquals(p2.dbFileName, ClientDb.getInstance(ctx).dbName)
        assertEquals("p2p", prefs.connectionMode)
        assertEquals("", prefs.cfWorkerUrl)
        assertEquals("", prefs.cfClientToken)
        assertEquals("auto", prefs.themeMode)
        assertTrue(ClientDb.getInstance(ctx).listCallsFiltered().isEmpty())

        // Populate Profile 2 with its own settings and call row
        prefs.connectionMode = "vps"
        prefs.vpsUrl = "wss://p2.example.com/ws"
        prefs.vpsToken = "p2-vps-token"
        ClientDb.getInstance(ctx).upsertCall(
            JSONObject()
                .put("call_id", "call-p2")
                .put("direction", "outgoing")
                .put("sim_slot", 0)
                .put("remote_number", "+79990000002")
                .put("status", "ended")
                .put("started_at", 1_766_000_002_000L)
        )
        assertEquals(listOf("call-p2"), ClientDb.getInstance(ctx).listCallsFiltered().map { it.getString("call_id") })

        // Switch back to Profile 1 -> Profile 1 settings and DB are intact, zero leakage from Profile 2
        val backTo1 = ClientProfileManager.switchProfile(ctx, p1.id)
        assertNotNull(backTo1)
        assertTrue(backTo1!!.themeChanged)
        assertEquals(ClientDb.DEFAULT_DB_NAME, ClientDb.getInstance(ctx).dbName)
        assertEquals("cf", prefs.connectionMode)
        assertEquals("https://p1.example.workers.dev", prefs.cfWorkerUrl)
        assertEquals("p1-client-token", prefs.cfClientToken)
        assertEquals("", prefs.vpsUrl)
        assertEquals(listOf("call-p1"), ClientDb.getInstance(ctx).listCallsFiltered().map { it.getString("call_id") })

        // Switch back to Profile 2 -> Profile 2 data still preserved
        val backTo2 = ClientProfileManager.switchProfile(ctx, p2.id)
        assertNotNull(backTo2)
        assertEquals("vps", prefs.connectionMode)
        assertEquals("wss://p2.example.com/ws", prefs.vpsUrl)
        assertEquals("p2-vps-token", prefs.vpsToken)
        assertEquals(listOf("call-p2"), ClientDb.getInstance(ctx).listCallsFiltered().map { it.getString("call_id") })
    }

    @Test
    fun manager_autoNamesFromServerModelAndRespectsManualCustomRename() {
        val prefs = ClientPrefs(ctx)
        prefs.serverDeviceModel = "Pixel 6"
        ClientProfileManager.ensureInitialized(ctx, "Профиль")

        val p2 = ClientProfileManager.createEmptyProfile(ctx, "Профиль").meta
        assertEquals("Профиль", p2.name)
        assertFalse(p2.isCustomName)

        // First server model telemetry renames automatically
        val autoRenamed = ClientProfileManager.onServerDeviceModelObserved(ctx, "Redmi Note 8 Pro")
        assertNotNull(autoRenamed)
        assertEquals("Redmi Note 8 Pro", autoRenamed!!.name)
        assertFalse(autoRenamed.isCustomName)
        assertEquals("Redmi Note 8 Pro", ClientProfileManager.getActiveProfile(ctx).name)

        // Manual rename sets isCustomName = true
        val manual = ClientProfileManager.renameProfile(ctx, p2.id, "Рабочий телефон", "Профиль")
        assertNotNull(manual)
        assertEquals("Рабочий телефон", manual!!.name)
        assertTrue(manual.isCustomName)

        // Subsequent server model telemetry must NOT overwrite custom name
        val ignored = ClientProfileManager.onServerDeviceModelObserved(ctx, "Galaxy S24 Ultra")
        assertNull(ignored)
        assertEquals("Рабочий телефон", ClientProfileManager.getActiveProfile(ctx).name)
    }

    @Test
    fun manager_atomicImportModes_failedUntouched_newProfileSeparate_overwritePreservesDbAndName() {
        val prefs = ClientPrefs(ctx)
        prefs.connectionMode = "cf"
        prefs.cfWorkerUrl = "https://original.example.workers.dev"
        prefs.cfClientToken = "orig-cf-client"
        prefs.cfE2eKey = "orig-cf-e2e"
        prefs.serverDeviceModel = "Redmi Note 8 Pro"

        val p1 = ClientProfileManager.ensureInitialized(ctx, "Профиль")
        assertEquals("Redmi Note 8 Pro", p1.name)
        ClientDb.getInstance(ctx).upsertCall(
            JSONObject()
                .put("call_id", "keep-in-p1")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("remote_number", "+79995550001")
                .put("status", "ended")
                .put("started_at", 1_766_000_010_000L)
        )

        val importedSnapshot = makeRichSnapshot()
        val encryptedBytes = ClientProfileCodec.exportToJson(
            name = "Redmi Note 8 Pro",
            snapshot = importedSnapshot,
            appVersion = "1.1.2",
            appVersionCode = 27,
            includeSecrets = true,
            password = "ImportPass#123"
        ).toByteArray(Charsets.UTF_8)

        // 1) Failed imports (wrong password / corrupt bytes) must leave state 100% untouched
        val (badPwdRes, badPwdErr) = ClientProfileManager.importAsNewProfile(
            ctx, encryptedBytes, "WrongPassword!", "Профиль"
        )
        assertNull(badPwdRes)
        assertEquals(ClientProfileCodec.ImportError.WrongPassword, badPwdErr)

        val (corruptRes, corruptErr) = ClientProfileManager.importOverwriteActive(
            ctx, "not-json-at-all".toByteArray(Charsets.UTF_8), null
        )
        assertNull(corruptRes)
        assertEquals(ClientProfileCodec.ImportError.InvalidFile, corruptErr)

        assertEquals(1, ClientProfileManager.listProfiles(ctx).size)
        assertEquals(p1.id, ClientProfileManager.getActiveProfile(ctx).id)
        assertEquals("https://original.example.workers.dev", prefs.cfWorkerUrl)
        assertEquals("orig-cf-client", prefs.cfClientToken)
        assertEquals(listOf("keep-in-p1"), ClientDb.getInstance(ctx).listCallsFiltered().map { it.getString("call_id") })

        // 2) importAsNewProfile creates a separate profile with #1/#2 naming without overwriting Profile 1
        val (newRes, newErr) = ClientProfileManager.importAsNewProfile(
            ctx, encryptedBytes, "ImportPass#123", "Профиль"
        )
        assertNull(newErr)
        assertNotNull(newRes)
        assertTrue(newRes!!.secretsIncluded)

        val allAfterNew = ClientProfileManager.listProfiles(ctx)
        assertEquals(2, allAfterNew.size)
        assertEquals("Redmi Note 8 Pro #1", allAfterNew.first { it.id == p1.id }.name)
        assertEquals("Redmi Note 8 Pro #2", newRes.outcome.meta.name)
        assertEquals("https://tone-relay.example.workers.dev", prefs.cfWorkerUrl)
        assertEquals("SECRET_CF_CLIENT_TOK_4422", prefs.cfClientToken)
        assertEquals("SECRET_CF_API_TOKEN_9900", prefs.cfApiToken)
        assertTrue(ClientDb.getInstance(ctx).listCallsFiltered().isEmpty())

        // Switch back to Profile 1 -> its original settings & DB call are completely intact
        ClientProfileManager.switchProfile(ctx, p1.id)
        assertEquals("https://original.example.workers.dev", prefs.cfWorkerUrl)
        assertEquals("orig-cf-client", prefs.cfClientToken)
        assertEquals(listOf("keep-in-p1"), ClientDb.getInstance(ctx).listCallsFiltered().map { it.getString("call_id") })

        // 3) importOverwriteActive updates active profile settings while preserving its name & DB
        val overwriteSnap = ClientProfileSnapshot(
            connectionMode = "vps",
            vpsUrl = "wss://overwritten.example.com/ws",
            themeMode = "light",
            language = "en",
            secrets = ProfileSecrets(
                vpsToken = "overwritten-vps-tok",
                vpsE2eKey = "overwritten-vps-e2e"
            )
        )
        val overwriteBytes = ClientProfileCodec.exportToJson(
            name = "DifferentNameIgnoredOnOverwrite",
            snapshot = overwriteSnap,
            appVersion = "1.1.2",
            appVersionCode = 27,
            includeSecrets = true,
            password = "OverwritePass#1"
        ).toByteArray(Charsets.UTF_8)

        val (owRes, owErr) = ClientProfileManager.importOverwriteActive(ctx, overwriteBytes, "OverwritePass#1")
        assertNull(owErr)
        assertNotNull(owRes)
        assertEquals(p1.id, owRes!!.outcome.meta.id)
        assertEquals("Redmi Note 8 Pro #1", owRes.outcome.meta.name)
        assertEquals(ClientDb.DEFAULT_DB_NAME, owRes.outcome.meta.dbFileName)
        assertEquals("vps", prefs.connectionMode)
        assertEquals("wss://overwritten.example.com/ws", prefs.vpsUrl)
        assertEquals("overwritten-vps-tok", prefs.vpsToken)
        assertEquals("overwritten-vps-e2e", prefs.vpsE2eKey)
        assertEquals("light", prefs.themeMode)
        assertEquals(listOf("keep-in-p1"), ClientDb.getInstance(ctx).listCallsFiltered().map { it.getString("call_id") })
    }

    @Test
    fun manager_deleteGuardPreventsDeletingLastAndDeletingInactiveCleansDbAndNormalizesNumbering() {
        val prefs = ClientPrefs(ctx)
        prefs.serverDeviceModel = "Redmi Note 8 Pro"
        val p1 = ClientProfileManager.ensureInitialized(ctx, "Профиль")

        // Cannot delete the last remaining profile
        assertNull(ClientProfileManager.deleteProfile(ctx, p1.id))
        assertEquals(1, ClientProfileManager.listProfiles(ctx).size)

        // Create 2nd profile and give it the same base name -> #1 and #2
        val p2 = ClientProfileManager.createEmptyProfile(ctx, "Профиль").meta
        ClientProfileManager.onServerDeviceModelObserved(ctx, "Redmi Note 8 Pro")
        ClientDb.getInstance(ctx).upsertCall(
            JSONObject()
                .put("call_id", "p2-temp-call")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("remote_number", "+79997776655")
                .put("status", "ended")
                .put("started_at", 1_766_000_020_000L)
        )
        assertTrue(ctx.getDatabasePath(p2.dbFileName).exists())

        val pair = ClientProfileManager.listProfiles(ctx)
        assertEquals(2, pair.size)
        assertEquals("Redmi Note 8 Pro #1", pair.first { it.id == p1.id }.name)
        assertEquals("Redmi Note 8 Pro #2", pair.first { it.id == p2.id }.name)

        // Switch to Profile 1, then delete non-active Profile 2
        ClientProfileManager.switchProfile(ctx, p1.id)
        val delOutcome = ClientProfileManager.deleteProfile(ctx, p2.id)
        assertNull(delOutcome) // Non-active deletion does not switch active profile
        assertFalse(ctx.getDatabasePath(p2.dbFileName).exists())

        val remaining = ClientProfileManager.listProfiles(ctx)
        assertEquals(1, remaining.size)
        assertEquals(p1.id, remaining[0].id)
        assertEquals("Redmi Note 8 Pro", remaining[0].name)
    }

    companion object {
        private const val REGISTRY_PREFS = "tone_profiles_registry"
        private const val TMP_RESET_DB = "__test_reset_tmp.db"
    }
}
