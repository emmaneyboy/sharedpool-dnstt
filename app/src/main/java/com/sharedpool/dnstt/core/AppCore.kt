package com.sharedpool.dnstt.core

import com.sharedpool.dnstt.data.Profile
import com.sharedpool.dnstt.data.ProfileIds
import com.sharedpool.dnstt.mobile.Core
import com.sharedpool.dnstt.mobile.Protector
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thin Kotlin facade over the gomobile-generated Core. All network operations
 * are blocking and must be invoked off the main thread.
 */
object EngineBridge {
    // gomobile maps `func NewCore() *Core` to a public no-arg constructor and
    // lower-camel-cases exported Go methods (Start -> start, PollJSON -> pollJSON).
    val core: Core by lazy { Core() }

    fun version(): String = runCatching { core.version() }.getOrDefault("unknown")

    fun defaultsJson(): String? = runCatching { core.defaultsJSON() }.getOrNull()

    fun isRunning(): Boolean = runCatching { core.isRunning() }.getOrDefault(false)

    fun start(configJson: String, protector: Protector): Result<JSONObject> = runCatching {
        JSONObject(core.start(configJson, protector))
    }

    fun stop(): Result<Unit> = runCatching { core.stop() }

    fun updateSettings(settings: PoolSettings): Result<Unit> = runCatching {
        core.updateSettings(settings.toJson().toString())
    }

    fun validateClone(config: CloneConfig): Result<JSONObject> = runCatching {
        JSONObject(core.validateCloneJSON(config.toJson().toString()))
    }

    fun upsertClone(config: CloneConfig): Result<CloneStatus> = runCatching {
        CloneStatus.fromJson(JSONObject(core.upsertClone(config.toJson().toString())))
    }

    fun removeClone(id: String): Result<Unit> = runCatching { core.removeClone(id) }

    fun poolAction(request: JSONObject): Result<PoolSnapshot> = runCatching {
        PoolSnapshot.fromJson(JSONObject(core.poolAction(request.toString())))
    }

    fun exportPool(): Result<String> = runCatching { core.exportPool() }

    fun importPool(data: String, merge: Boolean): Result<Unit> = runCatching {
        core.importPool(data, merge)
    }

    fun logs(level: String, cloneId: String, afterSeq: Long, limit: Int = 500): Result<LogsResult> =
        runCatching {
            val q = JSONObject().apply {
                if (level.isNotBlank() && level != "all") put("level", level)
                if (cloneId.isNotBlank()) put("cloneId", cloneId)
                put("afterSeq", afterSeq)
                put("limit", limit)
            }
            LogsResult.fromJson(core.logs(q.toString()))
        }

    fun telemetry(): Telemetry? = runCatching { Telemetry.fromJson(core.pollJSON()) }.getOrNull()
}

object EngineConfigBuilder {
    fun engineConfig(profile: Profile): String = JSONObject().apply {
        put("pool", profile.pool.toJson())
        put("resolvers", JSONArray().apply { profile.resolvers.forEach { put(it.toJson()) } })
        put("clones", JSONArray().apply { profile.clones.forEach { put(it.toJson()) } })
        put("balancer", profile.balancer.toJson())
        put("logCapacity", 2000)
    }.toString()
}

/** High-level blocking mutations shared by UI screens and the VPN service. */
object CoreActions {
    /**
     * Validates a clone via the Go core, then stores it in the active profile.
     * If the engine is running the clone is upserted live first. Returns the
     * saved clone (possibly with a Go-generated id) or an error message.
     */
    fun saveClone(store: com.sharedpool.dnstt.data.ProfileStore, draft: CloneConfig): Result<CloneConfig> {
        val existingProfile = store.activeProfile()
        var candidate = draft
        if (candidate.id.isBlank()) {
            candidate = candidate.copy(
                id = ProfileIds.newCloneId(existingProfile.clones.map { it.id }.toSet())
            )
        }
        val validated = EngineBridge.validateClone(candidate).getOrElse { return Result.failure(it) }
        // Keep the user's id/name/source, but take normalized domain, key and
        // SSH fields from the core's validation output.
        val normalized = CloneConfig.fromJson(validated)
        val finalClone = candidate.copy(
            name = candidate.name.trim(),
            domain = normalized.domain,
            publicKey = normalized.publicKey,
            ssh = normalized.ssh,
            udpgw = normalized.udpgw,
        )
        if (EngineBridge.isRunning()) {
            EngineBridge.upsertClone(finalClone).getOrElse { return Result.failure(it) }
        }
        store.updateActive { p ->
            val idx = p.clones.indexOfFirst { it.id == finalClone.id }
            val updated = if (idx >= 0) {
                p.clones.toMutableList().also { it[idx] = finalClone }
            } else {
                p.clones + finalClone
            }
            p.copy(clones = updated)
        }
        return Result.success(finalClone)
    }

    fun removeClone(store: com.sharedpool.dnstt.data.ProfileStore, id: String): Result<Unit> {
        if (EngineBridge.isRunning()) {
            EngineBridge.removeClone(id).getOrElse { return Result.failure(it) }
        }
        store.updateActive { p -> p.copy(clones = p.clones.filterNot { it.id == id }) }
        return Result.success(Unit)
    }

    /**
     * Saves pool settings into the active profile and applies them live when
     * the engine is running. Returns the saved profile or an error.
     */
    fun savePoolSettings(
        store: com.sharedpool.dnstt.data.ProfileStore,
        settings: PoolSettings,
        tun: com.sharedpool.dnstt.data.TunSettings? = null,
        balancer: BalancerConfig? = null,
    ): Result<com.sharedpool.dnstt.data.Profile> {
        if (EngineBridge.isRunning()) {
            EngineBridge.updateSettings(settings).getOrElse { return Result.failure(it) }
        }
        val saved = store.updateActive { p ->
            p.copy(
                pool = settings,
                tun = tun ?: p.tun,
                balancer = balancer ?: p.balancer,
            )
        } ?: return Result.failure(IllegalStateException("No active profile"))
        return Result.success(saved)
    }

    /** Applies a live pool action and mirrors the returned snapshot into the profile. */
    fun poolAction(
        store: com.sharedpool.dnstt.data.ProfileStore,
        request: JSONObject,
    ): Result<PoolSnapshot> {
        val snapshot = EngineBridge.poolAction(request).getOrElse { return Result.failure(it) }
        if (EngineBridge.isRunning()) {
            store.syncActivePool(snapshot)
        }
        return Result.success(snapshot)
    }
}
