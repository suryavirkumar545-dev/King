package com.lagradost.cloudstream3.ui.account

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.CycleInterpolator
import android.view.animation.TranslateAnimation
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.CommonActivity.loadThemes
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.ActivityAccessGateBinding
import com.lagradost.cloudstream3.utils.UIHelper.enableEdgeToEdgeCompat
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.setNavigationBarColorCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AccessGateActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FORWARD_DATA = "extra_forward_data"
        const val EXTRA_FORWARD_ACTION = "extra_forward_action"
        const val EXTRA_FORWARD_TYPE = "extra_forward_type"
        const val EXTRA_FORWARD_EXTRAS = "extra_forward_extras"
    }

    private lateinit var binding: ActivityAccessGateBinding
    private var isVerifying = false
    private var isExpiredLocked = false
    private var cooldownTimer: CountDownTimer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Prevent screenshots/recording on the access gate screen
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        loadThemes(this)
        enableEdgeToEdgeCompat()
        setNavigationBarColorCompat(R.attr.primaryBlackBackground)

        // If already unlocked with a valid non-expired session, proceed immediately
        if (AccessGateManager.isUnlocked(this)) {
            openAppEntry()
            return
        }

        binding = ActivityAccessGateBinding.inflate(layoutInflater)
        setContentView(binding.root)
        fixSystemBarsPadding(binding.root, padTop = false)

        // Constrain card width nicely on TV / tablets
        binding.accessGateCard.post {
            val maxPx = (440 * resources.displayMetrics.density).toInt()
            val lp = binding.accessGateCard.layoutParams
            if (binding.accessGateCard.width > maxPx) {
                lp.width = maxPx
                binding.accessGateCard.layoutParams = lp
            }
        }

        // Back button closes the entire app instead of bypassing the login gate
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finishAffinity()
            }
        })

        binding.accessGateUnlockButton.setOnClickListener {
            attemptUnlock()
        }

        binding.accessGateKeyInput.setOnEditorActionListener { _, actionId, event ->
            val isDone = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                (event != null && event.action == KeyEvent.ACTION_DOWN &&
                    (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER))
            if (isDone) {
                attemptUnlock()
                true
            } else {
                false
            }
        }

        binding.accessGateKeyInput.requestFocus()
        applyInitialGateState()
        checkExpiryWithNetworkClock()
    }

    override fun onResume() {
        super.onResume()
        if (!::binding.isInitialized) return
        if (AccessGateManager.isExpired(this)) {
            lockAsExpired()
        } else {
            val remaining = AccessGateManager.remainingCooldownSeconds(this)
            if (remaining > 0) {
                startCooldownUi(remaining)
            }
        }
    }

    override fun onDestroy() {
        cooldownTimer?.cancel()
        cooldownTimer = null
        super.onDestroy()
    }

    private fun applyInitialGateState() {
        if (AccessGateManager.isExpired(this)) {
            lockAsExpired()
            return
        }
        val remaining = AccessGateManager.remainingCooldownSeconds(this)
        if (remaining > 0) {
            startCooldownUi(remaining)
        }
    }

    private fun checkExpiryWithNetworkClock() {
        lifecycleScope.launch(Dispatchers.IO) {
            val netMs = AccessGateManager.fetchNetworkTimeMs() ?: return@launch
            val expired = AccessGateManager.isExpired(applicationContext, netMs)
            if (expired) {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        lockAsExpired()
                    }
                }
            }
        }
    }

    private fun attemptUnlock() {
        if (isVerifying || isExpiredLocked) return
        val remaining = AccessGateManager.remainingCooldownSeconds(this)
        if (remaining > 0) {
            startCooldownUi(remaining)
            return
        }

        val rawInput = binding.accessGateKeyInput.text?.toString().orEmpty()
        hideKeyboard()
        setLoading(true)
        binding.accessGateErrorText.isVisible = false

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val netMs = AccessGateManager.fetchNetworkTimeMs()
                AccessGateManager.verifyAndUnlock(applicationContext, rawInput, netMs)
            }

            if (isFinishing || isDestroyed) return@launch
            setLoading(false)

            when (result) {
                is AccessGateManager.UnlockResult.Success -> {
                    openAppEntry()
                }
                is AccessGateManager.UnlockResult.Empty -> {
                    showError(getString(R.string.access_gate_error_empty))
                    shakeCard()
                }
                is AccessGateManager.UnlockResult.Invalid -> {
                    binding.accessGateKeyInput.text?.clear()
                    showError(getString(R.string.access_gate_error_invalid))
                    shakeCard()
                    binding.accessGateKeyInput.requestFocus()
                }
                is AccessGateManager.UnlockResult.Expired -> {
                    lockAsExpired()
                    shakeCard()
                }
                is AccessGateManager.UnlockResult.Cooldown -> {
                    binding.accessGateKeyInput.text?.clear()
                    startCooldownUi(result.remainingSeconds)
                    shakeCard()
                }
            }
        }
    }

    private fun lockAsExpired() {
        isExpiredLocked = true
        cooldownTimer?.cancel()
        binding.accessGateKeyInput.isEnabled = false
        binding.accessGateInputLayout.isEnabled = false
        binding.accessGateUnlockButton.isEnabled = false
        binding.accessGateProgress.isVisible = false
        binding.accessGateUnlockButton.text = getString(R.string.access_gate_unlock)
        showError(getString(R.string.access_gate_error_expired))
    }

    private fun startCooldownUi(seconds: Int) {
        cooldownTimer?.cancel()
        binding.accessGateUnlockButton.isEnabled = false
        binding.accessGateKeyInput.isEnabled = false

        cooldownTimer = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                if (isExpiredLocked || isFinishing || isDestroyed) return
                val secLeft = (((millisUntilFinished) + 999L) / 1000L).toInt().coerceAtLeast(1)
                showError(getString(R.string.access_gate_error_cooldown, secLeft))
            }

            override fun onFinish() {
                if (isExpiredLocked || isFinishing || isDestroyed) return
                binding.accessGateUnlockButton.isEnabled = true
                binding.accessGateKeyInput.isEnabled = true
                binding.accessGateErrorText.isVisible = false
                binding.accessGateKeyInput.requestFocus()
            }
        }.start()
    }

    private fun setLoading(loading: Boolean) {
        isVerifying = loading
        binding.accessGateProgress.isVisible = loading
        binding.accessGateUnlockButton.isEnabled = !loading && !isExpiredLocked
        binding.accessGateKeyInput.isEnabled = !loading && !isExpiredLocked
        binding.accessGateUnlockButton.text = if (loading) {
            getString(R.string.access_gate_verifying)
        } else {
            getString(R.string.access_gate_unlock)
        }
    }

    private fun showError(message: String) {
        binding.accessGateErrorText.text = message
        binding.accessGateErrorText.isVisible = true
    }

    private fun shakeCard() {
        val anim = TranslateAnimation(0f, 12f, 0f, 0f).apply {
            duration = 320L
            interpolator = CycleInterpolator(3f)
        }
        binding.accessGateCard.startAnimation(anim)
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(binding.accessGateKeyInput.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun openAppEntry() {
        val nextIntent = Intent(this, AccountSelectActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            val forwardAction = intent?.getStringExtra(EXTRA_FORWARD_ACTION)
            val forwardType = intent?.getStringExtra(EXTRA_FORWARD_TYPE)
            val forwardData: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent?.getParcelableExtra(EXTRA_FORWARD_DATA, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(EXTRA_FORWARD_DATA)
            }
            val forwardExtras = intent?.getBundleExtra(EXTRA_FORWARD_EXTRAS)
            if (forwardAction != null) action = forwardAction
            if (forwardData != null && forwardType != null) {
                setDataAndType(forwardData, forwardType)
            } else if (forwardData != null) {
                data = forwardData
            } else if (forwardType != null) {
                type = forwardType
            }
            if (forwardExtras != null) putExtras(forwardExtras)
        }
        startActivity(nextIntent)
        finish()
    }
}
