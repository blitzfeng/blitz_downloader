package com.blitz.downloader.activity

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.blitz.downloader.R
import com.blitz.downloader.databinding.ActivityRecoveryAuthorPostsBinding
import com.blitz.downloader.util.DouyinCookieStore
import com.blitz.downloader.viewmodel.AuthorPostsRequest
import com.blitz.downloader.viewmodel.ShellNavViewModel

/** 从恢复页单独打开作品列表，返回时保留原作者所在的分页和滚动位置。 */
class RecoveryAuthorPostsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val authorId = intent.getStringExtra(EXTRA_AUTHOR_ID).orEmpty()
        if (authorId.isBlank()) {
            finish()
            return
        }
        val nickname = intent.getStringExtra(EXTRA_NICKNAME).orEmpty()
        DouyinCookieStore.init(this)
        DouyinCookieStore.restoreIntoClient()
        // 与列表共享导航请求。旋转沿用已消费的 ViewModel，进程重建时重新加载作者。
        ViewModelProvider(this, viewModelFactory {
            initializer { ShellNavViewModel(AuthorPostsRequest(authorId, nickname)) }
        })[ShellNavViewModel::class.java]
        val binding = ActivityRecoveryAuthorPostsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.title = getString(R.string.recovery_author_posts_title, nickname)
        binding.toolbar.setNavigationOnClickListener { finish() }
    }

    companion object {
        private const val EXTRA_AUTHOR_ID = "author_id"
        private const val EXTRA_NICKNAME = "nickname"

        fun intentFor(context: Context, authorId: String, nickname: String) =
            Intent(context, RecoveryAuthorPostsActivity::class.java)
                .putExtra(EXTRA_AUTHOR_ID, authorId)
                .putExtra(EXTRA_NICKNAME, nickname)
    }
}
