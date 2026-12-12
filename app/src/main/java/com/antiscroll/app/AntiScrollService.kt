package com.antiscroll.app

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.net.URL
import kotlin.concurrent.thread

class AntiScrollService : AccessibilityService() {

    private val GIST_URL = "https://gist.githubusercontent.com/franzkafza/6c42ef7885fe2e7edbfb421409839b9d/raw/questions.txt"

    data class Question(val q: String, val options: List<String>, val correct: Int)

    private var pool = mutableListOf<Question>()
    private val solvedTitles = mutableSetOf<String>()
    
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var isLocked = false

    private var shortSwipes = 0
    private var chatSwipes = 0
    private var lastChatSwipeTime = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        syncGist()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || isLocked) return

        val pkg = event.packageName?.toString() ?: return
        val root = rootInActiveWindow ?: return

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            handleScrollEvent(pkg, root)
        }
    }

    private fun handleScrollEvent(pkg: String, root: AccessibilityNodeInfo) {
        val now = System.currentTimeMillis()

        // Tier 1: Shorts / Reels (2 swipes = lock)
        if (isShortsOrReels(pkg, root)) {
            shortSwipes++
            if (shortSwipes >= 2) {
                engageLock(questionCount = 5, reason = "Shorts Limit Exceeded")
            }
            return
        }

        // Tier 2: Chat apps (30 swipes within 60s)
        val chatPackages = listOf(
            "com.whatsapp", "org.telegram.messenger", "com.discord",
            "com.facebook.orca", "com.google.android.apps.messaging"
        )

        if (chatPackages.contains(pkg) || pkg == "com.google.android.youtube") {
            if (now - lastChatSwipeTime > 60_000) {
                chatSwipes = 0
            }
            lastChatSwipeTime = now
            chatSwipes++

            if (chatSwipes >= 30) {
                engageLock(questionCount = 1, reason = "Prolonged Chat/Feed Scrolling")
            }
        }
    }

    private fun isShortsOrReels(pkg: String, root: AccessibilityNodeInfo): Boolean {
        if (pkg == "com.google.android.youtube") {
            return root.findAccessibilityNodeInfosByViewId("com.google.android.youtube:id/reel_recycler").isNotEmpty() ||
                   root.findAccessibilityNodeInfosByText("Dislike this short").isNotEmpty()
        }
        if (pkg == "com.instagram.android") {
            return root.findAccessibilityNodeInfosByViewId("com.instagram.android:id/clips_swipe_refresh_container").isNotEmpty()
        }
        if (pkg == "com.zhiliaoapp.musically" || pkg == "com.ss.android.ugc.trill") {
            return true
        }
        return false
    }

    private fun syncGist() {
        thread {
            try {
                val text = URL("$GIST_URL?t=${System.currentTimeMillis()}").readText()
                val parsed = parseTxt(text)
                if (parsed.isNotEmpty()) {
                    pool.clear()
                    pool.addAll(parsed)
                }
            } catch (e: Exception) {
                if (pool.isEmpty()) {
                    pool.add(Question("What is 14 × 6?", listOf("74", "84", "94", "86"), 1))
                    pool.add(Question("What is 250 − 87?", listOf("163", "173", "153", "167"), 0))
                }
            }
        }
    }

    private fun parseTxt(text: String): List<Question> {
        val blocks = text.split("---")
        val result = mutableListOf<Question>()
        for (b in blocks) {
            val lines = b.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
            val qLine = lines.find { it.startsWith("Q:", true) }
            val optLines = lines.filter { it.matches(Regex("^\\*?[A-D]:.*", RegexOption.IGNORE_CASE)) }
            if (qLine != null && optLines.size >= 2) {
                var correct = 0
                val opts = optLines.mapIndexed { idx, s ->
                    if (s.startsWith("*")) {
                        correct = idx
                        s.replace(Regex("^\\*?[A-D]:\\s*"), "")
                    } else {
                        s.replace(Regex("^[A-D]:\\s*"), "")
                    }
                }
                result.add(Question(qLine.replace(Regex("^Q:\\s*"), ""), opts, correct))
            }
        }
        return result
    }

    private fun engageLock(questionCount: Int, reason: String) {
        if (isLocked) return
        isLocked = true

        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)

        var unasked = pool.filter { !solvedTitles.contains(it.q) }.toMutableList()
        if (unasked.size < questionCount) {
            solvedTitles.clear()
            unasked = pool.toMutableList()
        }
        unasked.shuffle()
        val questionsToSolve = unasked.take(questionCount)

        Handler(Looper.getMainLooper()).post {
            showOverlayUI(questionsToSolve, reason)
        }
    }

    private fun showOverlayUI(questions: List<Question>, reason: String) {
        var currentIndex = 0

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#08080C"))
            gravity = Gravity.CENTER
            setPadding(60, 60, 60, 60)
            isClickable = true
            isFocusable = true
        }

        val badge = TextView(this).apply {
            setTextColor(Color.parseColor("#FF4757"))
            textSize = 12f
            text = "ATTENTION LOCK • $reason"
        }
        layout.addView(badge)

        val title = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(0, 30, 0, 50)
            text = questions[0].q
        }
        layout.addView(title)

        val optionsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        layout.addView(optionsBox)

        fun renderOptions() {
            optionsBox.removeAllViews()
            val q = questions[currentIndex]
            title.text = "${currentIndex + 1}/${questions.size}: ${q.q}"

            for ((idx, opt) in q.options.withIndex()) {
                val btn = Button(this).apply {
                    text = opt
                    setBackgroundColor(Color.parseColor("#1C1C24"))
                    setTextColor(Color.WHITE)
                    setOnClickListener {
                        if (idx == q.correct) {
                            solvedTitles.add(q.q)
                            currentIndex++
                            if (currentIndex >= questions.size) {
                                releaseLock()
                            } else {
                                renderOptions()
                            }
                        } else {
                            title.text = "Incorrect! Resetting batch."
                            postDelayed({
                                currentIndex = 0
                                renderOptions()
                            }, 600)
                        }
                    }
                }
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 10, 0, 10) }
                optionsBox.addView(btn, params)
            }
        }

        renderOptions()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        overlayView = layout
        windowManager?.addView(overlayView, params)
    }

    private fun releaseLock() {
        overlayView?.let { windowManager?.removeView(it) }
        overlayView = null
        shortSwipes = 0
        chatSwipes = 0
        isLocked = false
    }

    override fun onInterrupt() { releaseLock() }
}
