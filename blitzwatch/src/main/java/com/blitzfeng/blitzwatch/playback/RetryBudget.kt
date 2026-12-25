package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.connection.Problem

internal class RetryBudget {
    private var attempts = 0
    private var renewed = false

    fun backoff(problem: Problem): Long? {
        if (attempts >= 2) return null
        when (problem) {
            Problem.NETWORK -> Unit
            Problem.SIGN_EXPIRED -> if (renewed) return null else renewed = true
            else -> return null
        }
        return 500L shl attempts++
    }
}
