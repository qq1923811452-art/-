package com.mistbell.tavern.v3.feature.era.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal enum class EraControlOwner {
    PLAYER,
    AI_CHAT,
    AUTOMATION,
    SYSTEM,
}

internal data class EraControlLease(
    val owner: EraControlOwner,
    val token: String,
    val acquiredAtMs: Long,
    val expiresAtMs: Long,
) {
    fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAtMs
}

internal interface EraControlGate {
    val activeLease: StateFlow<EraControlLease?>

    fun tryAcquire(
        owner: EraControlOwner,
        ttlMs: Long = DEFAULT_TTL_MS,
    ): EraControlLease?

    fun renew(
        lease: EraControlLease,
        ttlMs: Long = DEFAULT_TTL_MS,
    ): Boolean

    fun release(lease: EraControlLease)

    fun releaseCurrent()

    fun current(): EraControlLease?

    companion object {
        const val DEFAULT_TTL_MS = 8_000L
    }
}

/**
 * App 侧单进程独占控制租约，防止玩家点击与 AI 代操作在同一回合双发引擎输入。
 * 租约在下一次 snapshot/turn 到达或 TTL 到期时释放；只读状态读取不受租约限制。
 */
internal class EraControlGateImpl(
    private val clock: () -> Long = System::currentTimeMillis,
) : EraControlGate {
    private val _activeLease = MutableStateFlow<EraControlLease?>(null)
    override val activeLease: StateFlow<EraControlLease?> = _activeLease.asStateFlow()

    @Synchronized
    override fun tryAcquire(
        owner: EraControlOwner,
        ttlMs: Long,
    ): EraControlLease? {
        val now = clock()
        val safeTtl = ttlMs.coerceAtLeast(MIN_TTL_MS)
        val existing = _activeLease.value
        if (existing != null && !existing.isExpired(now) && existing.owner != owner) {
            return null
        }
        val token = if (existing != null && existing.owner == owner) existing.token else UUID.randomUUID().toString()
        val lease =
            EraControlLease(
                owner = owner,
                token = token,
                acquiredAtMs = now,
                expiresAtMs = now + safeTtl,
            )
        _activeLease.value = lease
        return lease
    }

    @Suppress("ReturnCount")
    @Synchronized
    override fun renew(
        lease: EraControlLease,
        ttlMs: Long,
    ): Boolean {
        val now = clock()
        val existing = _activeLease.value ?: return false
        if (existing.token != lease.token || existing.isExpired(now)) return false
        val safeTtl = ttlMs.coerceAtLeast(MIN_TTL_MS)
        _activeLease.value = existing.copy(expiresAtMs = now + safeTtl)
        return true
    }

    @Synchronized
    override fun release(lease: EraControlLease) {
        val existing = _activeLease.value ?: return
        if (existing.token == lease.token) {
            _activeLease.value = null
        }
    }

    @Synchronized
    override fun releaseCurrent() {
        _activeLease.value = null
    }

    @Suppress("ReturnCount")
    @Synchronized
    override fun current(): EraControlLease? {
        val now = clock()
        val existing = _activeLease.value ?: return null
        if (existing.isExpired(now)) {
            _activeLease.value = null
            return null
        }
        return existing
    }

    private companion object {
        const val MIN_TTL_MS = 500L
    }
}
