package com.blitzfeng.blitzwatch.ui

import com.blitzfeng.blitzwatch.data.connection.ConnectionCheck
import com.blitzfeng.blitzwatch.data.connection.ConnectionFailure
import com.blitzfeng.blitzwatch.data.connection.Connections
import com.blitzfeng.blitzwatch.data.connection.LibraryScope
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.blitzwatch.data.connection.Publication
import com.blitzfeng.blitzwatch.data.connection.VerifiedConnection
import com.blitzfeng.core.pairing.Candidate
import com.blitzfeng.core.pairing.Outcome
import com.blitzfeng.core.pairing.PairingCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class Step { RESTORE, IDLE, LOGIN, DISCOVER, CHOOSE, VERIFY, READY, CONFIRM, SAVING, SAVED }

internal data class ConnectionState(
    val step: Step = Step.RESTORE,
    val saved: LibraryScope? = null,
    val address: String = saved?.site.orEmpty(),
    val username: String = "",
    val password: String = "",
    val accountId: Long? = null,
    val choices: List<Publication> = emptyList(),
    val selected: String? = null,
    val verified: Publication? = null,
    val problem: Problem? = null,
    val permission: String? = null,
    val locked: Boolean = false,
    val personalSite: String? = null,
) {
    val editable get() = step !in setOf(Step.RESTORE, Step.CONFIRM, Step.SAVING)
    val canTest get() = editable && (personalSite != null ||
        address.isNotBlank() && username.isNotBlank() && password.isNotEmpty())
    val canSave get() = step == Step.READY && verified != null && selected == verified.libraryId
    val checking get() = step == Step.LOGIN || step == Step.DISCOVER || step == Step.VERIFY
    override fun toString() = "ConnectionState($step, $problem)"
}

/** 由 WatchViewModel 在主线程驱动。每次修改都撤销旧结果的保存资格。 */
internal class ConnectionEditor(
    private val scope: CoroutineScope,
    private val repository: Connections,
    private val activate: (LibraryScope?, Boolean) -> Unit = { _, _ -> },
) {
    private val current = MutableStateFlow(ConnectionState())
    val state = current.asStateFlow()
    private var generation = 0L
    private var pending: Job? = null
    private var check: ConnectionCheck? = null
    private var result: VerifiedConnection? = null

    init {
        reload()
    }

    fun reload() {
        invalidate()
        val request = generation
        if (current.value.saved != null) activate(null, false)
        current.value = ConnectionState()
        pending = scope.launch {
            val restored = try {
                val source = repository.resume()
                ConnectionState(Step.IDLE, source.saved, locked = source.locked, personalSite = source.personalSite)
            } catch (_: ConnectionFailure) {
                ConnectionState(Step.IDLE, locked = true)
            }
            if (request != generation) return@launch
            current.value = restored
            activate(restored.saved, false)
        }
    }

    private fun invalidate() {
        generation++
        pending?.cancel()
        check = null
        result = null
    }

    fun leave() {
        val state = current.value
        if (!state.editable) return
        invalidate()
        current.value = ConnectionState(Step.IDLE, state.saved, locked = state.locked, personalSite = state.personalSite)
    }

    fun edit(
        address: String = current.value.address,
        username: String = current.value.username,
        password: String = current.value.password,
    ) {
        val before = current.value
        if (!before.editable) return
        invalidate()
        if (before.personalSite != null) {
            current.value = ConnectionState(Step.IDLE, before.saved, personalSite = before.personalSite)
            return
        }
        val sameIdentity = address == before.address && username == before.username
        current.value = ConnectionState(
            Step.IDLE, before.saved, address, username,
            password = if (sameIdentity) password else "", locked = before.locked,
        )
    }

    fun test(recheck: Boolean = false) {
        val before = current.value
        if (!before.editable || (if (recheck) before.saved == null else !before.canTest)) return
        invalidate()
        val draft = when {
            before.personalSite != null -> ConnectionState(Step.LOGIN, before.saved, before.personalSite,
                personalSite = before.personalSite)
            recheck -> ConnectionState(Step.LOGIN, before.saved)
            else -> ConnectionState(Step.LOGIN, before.saved, before.address, before.username, before.password, locked = before.locked)
        }
        current.value = draft
        val request = generation
        pending = scope.launch {
            try {
                val active = when {
                    recheck -> repository.recheck(requireNotNull(before.saved))
                    before.personalSite != null -> repository.personal()
                    else -> repository.login(draft.address, draft.username, draft.password)
                }
                if (request != generation) return@launch
                current.value = draft.copy(step = Step.DISCOVER, accountId = active.accountId)
                val choices = active.discover()
                if (request != generation) return@launch
                if (recheck && choices.none { it.libraryId == before.saved?.libraryId }) {
                    current.value = current.value.copy(step = Step.IDLE, problem = Problem.MISSING)
                    return@launch
                }
                check = active
                current.value = current.value.copy(step = Step.CHOOSE, choices = choices)
                choices.singleOrNull()?.let { verify(active, it.libraryId, request) }
            } catch (e: ConnectionFailure) {
                if (request == generation) failed(e.problem)
            }
        }
    }

    fun select(id: String) {
        val active = check ?: return
        val before = current.value
        if (!before.editable || before.choices.none { it.libraryId == id }) return
        invalidate()
        check = active
        val request = generation
        pending = scope.launch { verify(active, id, request) }
    }

    private suspend fun verify(active: ConnectionCheck, id: String, request: Long) {
        if (request != generation) return
        current.value = current.value.copy(step = Step.VERIFY, selected = id, verified = null, permission = null, problem = null)
        try {
            val connection = active.verify(id)
            if (generation != request || connection.scope.libraryId != id || connection.scope.accountId != active.accountId) return
            val permission = connection.probe()
            if (generation != request) return
            result = connection
            current.value = current.value.copy(step = Step.READY, verified = connection.publication, permission = permission)
        } catch (e: ConnectionFailure) {
            if (request == generation) failed(e.problem)
        }
    }

    private fun failed(problem: Problem) {
        val before = current.value
        if (problem == Problem.EXPIRED || problem == Problem.UNLOCK) {
            check = null
            current.value = ConnectionState(Step.IDLE, before.saved, before.address, before.username,
                problem = problem, locked = before.locked || problem == Problem.UNLOCK, personalSite = before.personalSite)
        } else {
            current.value = before.copy(step = if (check == null) Step.IDLE else Step.CHOOSE, problem = problem)
        }
    }

    suspend fun pairedLogin(input: Candidate, link: PairingCoordinator): ConnectionCheck =
        repository.pairedLogin(input, link::beginCommit)

    fun savePair(link: PairingCoordinator, verified: VerifiedConnection, permission: String?, before: ConnectionState) {
        if (current.value !== before || !before.editable) return
        if (before.personalSite != null) return
        current.value = before.copy(step = Step.SAVING)
        val request = generation
        scope.launch {
            try {
                verified.save()
                if (request != generation) return@launch
            } catch (e: ConnectionFailure) {
                if (request != generation) return@launch
                current.value = before
                link.finish(Outcome.STORAGE, e.problem.hint)
                return@launch
            }
            invalidate()
            current.value = ConnectionState(Step.SAVED, verified.scope, permission = permission)
            link.finish(Outcome.SAVED)
            activate(verified.scope, true)
        }
    }

    fun cancelConfirmation() {
        if (current.value.step == Step.CONFIRM) current.value = current.value.copy(step = Step.READY)
    }

    fun save(confirm: Boolean = false) {
        val before = current.value
        val connection = result ?: return
        if (confirm && before.step != Step.CONFIRM || !confirm && !before.canSave) return
        if (connection.publication != before.verified || connection.scope.libraryId != before.selected ||
            connection.scope.accountId != before.accountId
        ) return
        if (!confirm && (before.locked || before.saved != null && connection.scope != before.saved)) {
            current.value = before.copy(step = Step.CONFIRM, problem = null)
            return
        }
        current.value = before.copy(step = Step.SAVING, problem = null)
        val request = generation
        scope.launch {
            try {
                connection.save()
                if (request != generation) return@launch
                invalidate()
                current.value = ConnectionState(Step.SAVED, connection.scope, permission = before.permission,
                    personalSite = before.personalSite)
                activate(connection.scope, true)
            } catch (e: ConnectionFailure) {
                if (request == generation) current.value = before.copy(step = Step.READY, problem = e.problem)
            }
        }
    }
}
