package com.moyue.comic.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.moyue.comic.R
import com.moyue.comic.data.PageSource
import java.util.concurrent.Executors

/**
 * 胶片九宫格缩略图页（M1，对标 KOReader Page Browser / Mihon 缩略图导航）。
 *
 * 墨水屏适配：静态白底黑框网格、无平滑滚动动画；低分辨采样缩略图，
 * 关闭时立即释放线程池与当前持有引用，不与阅读器抢内存。
 */
class PageGridDialog(
    private val act: AppCompatActivity,
    private val total: Int,
    private val currentIndex: Int,
    private val source: PageSource,
    private val onPick: (Int) -> Unit
) : Dialog(act, android.R.style.Theme_Light_NoTitleBar_Fullscreen) {

    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private var closed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(act)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(PAPER)

        root.addView(act.mkHeader(
            act.getString(R.string.reader_thumb_title, total),
            onBack = { dismiss() }
        ))
        root.addView(act.mkLine())

        val rv = RecyclerView(act)
        rv.layoutManager = GridLayoutManager(act, 3)
        rv.adapter = ThumbAdapter(act, total, currentIndex) { pos ->
            dismiss()
            onPick(pos)
        }
        rv.scrollToPosition(currentIndex.coerceIn(0, (total - 1).coerceAtLeast(0)))
        root.addView(rv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        setContentView(root)
        window?.let { WindowCompat.setDecorFitsSystemWindows(it, false) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
    }

    override fun onStart() {
        super.onStart()
        window?.apply {
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            setBackgroundDrawable(ColorDrawable(PAPER))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = PAPER
            navigationBarColor = PAPER
            WindowInsetsControllerCompat(this, decorView).apply {
                isAppearanceLightStatusBars = true
                isAppearanceLightNavigationBars = true
            }
        }
    }

    override fun dismiss() {
        if (closed) return
        closed = true
        pool.shutdownNow()
        super.dismiss()
    }

    private inner class ThumbAdapter(
        private val ctx: Context,
        private val count: Int,
        private val curIdx: Int,
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<ThumbAdapter.VH>() {

        override fun getItemCount(): Int = count

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val cell = LinearLayout(ctx)
            cell.orientation = LinearLayout.VERTICAL
            cell.setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(8))
            cell.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )

            val frame = FrameLayout(ctx)
            frame.setBackgroundColor(LINE)
            val iv = ImageView(ctx)
            iv.scaleType = ImageView.ScaleType.FIT_CENTER
            iv.setBackgroundColor(PAPER)
            val lpImg = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            frame.addView(iv, lpImg)
            cell.addView(frame, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(150)
            ))

            val label = ctx.mkText("", 11f, false, INK)
            label.gravity = Gravity.CENTER
            label.setPadding(0, ctx.dp(4), 0, 0)
            cell.addView(label)
            return VH(cell, frame, iv, label)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val isCur = position == curIdx
            val pad = if (isCur) ctx.dp(3) else ctx.dp(1)
            holder.frame.setBackgroundColor(if (isCur) INK else LINE)
            holder.frame.setPadding(pad, pad, pad, pad)
            holder.label.text = "${position + 1}"
            holder.label.setTextColor(if (isCur) INK else INK2)
            holder.iv.setImageBitmap(null)
            holder.iv.tag = position

            holder.root.setOnClickListener { onClick(position) }

            val reqW = ctx.dp(140).coerceAtLeast(120)
            val reqH = ctx.dp(200).coerceAtLeast(160)
            pool.execute {
                if (closed || holder.iv.tag != position) return@execute
                val bmp: Bitmap? = try {
                    source.decode(position, reqW, reqH, false)
                } catch (e: Exception) {
                    null
                }
                if (closed) {
                    bmp?.recycle()
                    return@execute
                }
                main.post {
                    if (closed || holder.iv.tag != position) {
                        bmp?.recycle()
                        return@post
                    }
                    bmp?.setDensity(ctx.resources.displayMetrics.densityDpi)
                    holder.iv.setImageBitmap(bmp)
                }
            }
        }

        inner class VH(
            val root: View,
            val frame: FrameLayout,
            val iv: ImageView,
            val label: TextView
        ) : RecyclerView.ViewHolder(root)
    }
}
