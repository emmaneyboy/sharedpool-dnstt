package com.sharedpool.dnstt.data

import android.content.Context
import com.sharedpool.dnstt.core.PoolSnapshot
import com.sharedpool.dnstt.core.ResolverConfig
import com.sharedpool.dnstt.core.str
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent multi-profile store backed by app-private SharedPreferences.
 *
 * Profiles contain SSH credentials and private keys, so the app disables cloud
 * backup/device transfer for all of its data (see AndroidManifest and
 * res/xml/data_extraction_rules.xml) and never logs profile contents.
 */
class ProfileStore private constructor(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private val _profiles = MutableStateFlow<List<Profile>>(emptyList())
    val profiles: StateFlow<List<Profile>> = _profiles.asStateFlow()

    private val _activeProfileId = MutableStateFlow("")
    val activeProfileId: StateFlow<String> = _activeProfileId.asStateFlow()

    init {
        load()
    }

    private fun load() {
        synchronized(lock) {
            var loaded: List<Profile> = emptyList()
            var active = ""
            try {
                val raw = prefs.getString(KEY_STATE, null)
                if (!raw.isNullOrBlank()) {
                    val root = JSONObject(raw)
                    val arr = root.optJSONArray("profiles") ?: JSONArray()
                    loaded = (0 until arr.length()).mapNotNull { i ->
                        arr.optJSONObject(i)?.let { runCatching { Profile.fromJson(it) }.getOrNull() }
                    }.filter { it.id.isNotBlank() }
                    active = root.str("activeProfileId")
                }
            } catch (_: Exception) {
                // Corrupted or incompatible state: fall back to a clean default
                // profile rather than crashing at startup.
                loaded = emptyList()
            }
            if (loaded.isEmpty()) {
                val now = System.currentTimeMillis()
                loaded = listOf(
                    Profile(
                        id = DEFAULT_PROFILE_ID,
                        name = "Default",
                        createdAtMs = now,
                        updatedAtMs = now,
                    )
                )
                active = DEFAULT_PROFILE_ID
            }
            if (loaded.none { it.id == active }) {
                active = loaded.first().id
            }
            _profiles.value = loaded
            _activeProfileId.value = active
            persistLocked()
        }
    }

    private fun persistLocked() {
        val root = JSONObject().apply {
            put("version", 1)
            put("activeProfileId", _activeProfileId.value)
            put("profiles", JSONArray().apply { _profiles.value.forEach { put(it.toJson()) } })
        }
        prefs.edit().putString(KEY_STATE, root.toString()).apply()
    }

    fun activeProfile(): Profile = synchronized(lock) {
        val all = _profiles.value
        all.firstOrNull { it.id == _activeProfileId.value } ?: all.first()
    }

    fun profileById(id: String): Profile? = synchronized(lock) {
        _profiles.value.firstOrNull { it.id == id }
    }

    /** Inserts or updates a profile and returns the normalized saved value. */
    fun save(profile: Profile): Profile = synchronized(lock) {
        val now = System.currentTimeMillis()
        var toSave = profile
        if (toSave.id.isBlank()) {
            toSave = toSave.copy(id = ProfileIds.newProfileId())
        }
        if (toSave.name.isBlank()) {
            toSave = toSave.copy(name = "Profile")
        }
        toSave = toSave.copy(
            createdAtMs = if (toSave.createdAtMs == 0L) now else toSave.createdAtMs,
            updatedAtMs = now,
        )
        val current = _profiles.value.toMutableList()
        val idx = current.indexOfFirst { it.id == toSave.id }
        if (idx >= 0) current[idx] = toSave else current.add(toSave)
        _profiles.value = current
        persistLocked()
        toSave
    }

    fun updateActive(transform: (Profile) -> Profile): Profile? = synchronized(lock) {
        val active = activeProfile()
        val updated = transform(active).copy(id = active.id)
        val now = System.currentTimeMillis()
        val normalized = updated.copy(updatedAtMs = now)
        val current = _profiles.value.map { if (it.id == active.id) normalized else it }
        _profiles.value = current
        persistLocked()
        normalized
    }

    fun setActive(id: String): Boolean = synchronized(lock) {
        if (_profiles.value.none { it.id == id }) return false
        _activeProfileId.value = id
        persistLocked()
        true
    }

    fun createProfile(name: String, copyFrom: Profile? = null): Profile {
        val now = System.currentTimeMillis()
        val trimmed = name.trim().ifBlank { "New profile" }
        val profile = if (copyFrom != null) {
            val used = copyFrom.clones.map { it.id }.toMutableSet()
            val clones = copyFrom.clones.map { c ->
                val newId = ProfileIds.newCloneId(used, c.id.ifBlank { "clone" })
                used.add(newId)
                c.copy(id = newId, source = "")
            }
            copyFrom.copy(
                id = ProfileIds.newProfileId(),
                name = trimmed,
                clones = clones,
                createdAtMs = now,
                updatedAtMs = now,
            )
        } else {
            Profile(
                id = ProfileIds.newProfileId(),
                name = trimmed,
                createdAtMs = now,
                updatedAtMs = now,
            )
        }
        return save(profile)
    }

    /** Adds an imported profile under a fresh id, never overwriting one. */
    fun importProfile(imported: Profile): Profile = synchronized(lock) {
        val names = _profiles.value.map { it.name }.toSet()
        var name = imported.name.trim().ifBlank { "Imported profile" }.take(60)
        if (name in names) {
            name = generateSequence(2) { it + 1 }.map { "$name ($it)" }.first { it !in names }
        }
        save(imported.copy(id = ProfileIds.newProfileId(), name = name, createdAtMs = 0L))
    }

    fun renameProfile(id: String, newName: String): Profile? {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return null
        return synchronized(lock) {
            val existing = _profiles.value.firstOrNull { it.id == id } ?: return null
            save(existing.copy(name = trimmed))
        }
    }

    /** Deletes a profile. The final remaining profile cannot be deleted. */
    fun deleteProfile(id: String): Boolean = synchronized(lock) {
        val all = _profiles.value
        if (all.size <= 1 || all.none { it.id == id }) return false
        val remaining = all.filterNot { it.id == id }
        _profiles.value = remaining
        if (_activeProfileId.value == id) {
            _activeProfileId.value = remaining.first().id
        }
        persistLocked()
        true
    }

    /**
     * Mirrors a live pool snapshot (settings + resolvers) into the active
     * profile so Inspector mutations survive a reconnect.
     */
    fun syncActivePool(snapshot: PoolSnapshot): Profile? = updateActive { p ->
        p.copy(
            pool = snapshot.settings,
            resolvers = snapshot.resolvers.map { it.toConfig() },
        )
    }

    /** Replaces/persists the resolver list after an offline Inspector edit. */
    fun updateResolvers(transform: (List<ResolverConfig>) -> List<ResolverConfig>): Profile? =
        updateActive { p -> p.copy(resolvers = transform(p.resolvers)) }

    companion object {
        private const val PREFS_NAME = "sharedpool_profiles_v1"
        private const val KEY_STATE = "state"
        const val DEFAULT_PROFILE_ID = "default"

        @Volatile
        private var instance: ProfileStore? = null

        fun getInstance(context: Context): ProfileStore {
            return instance ?: synchronized(this) {
                instance ?: ProfileStore(context.applicationContext).also { instance = it }
            }
        }
    }
}
