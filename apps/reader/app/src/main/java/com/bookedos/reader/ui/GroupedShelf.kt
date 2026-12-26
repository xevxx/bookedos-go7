// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/** Only lay out the rows near the viewport, including when a search opens every author group. */
internal class GroupedShelf(context: Context) : RecyclerView(context) {
    private class Row(val frame: FrameLayout) : ViewHolder(frame)

    private val rowsAdapter = object : Adapter<Row>() {
        var rows: List<() -> View> = emptyList()
        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Row(FrameLayout(parent.context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        })

        override fun onBindViewHolder(holder: Row, position: Int) {
            holder.frame.removeAllViews()
            val child = rows[position]()
            val height = child.layoutParams?.height ?: LayoutParams.WRAP_CONTENT
            holder.frame.addView(child, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, height))
        }

        override fun onViewRecycled(holder: Row) {
            holder.frame.removeAllViews()
        }
    }

    private var moved = false
    private var scrollGeneration = 0

    init {
        layoutManager = LinearLayoutManager(context).apply { isItemPrefetchEnabled = false }
        itemAnimator = null
        overScrollMode = OVER_SCROLL_NEVER
        adapter = rowsAdapter
        addOnScrollListener(object : OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 && scrollState != SCROLL_STATE_IDLE) moved = true
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == SCROLL_STATE_IDLE && moved) {
                    moved = false
                    cleanAfterScroll()
                } else if (newState == SCROLL_STATE_DRAGGING) {
                    scrollGeneration++
                }
            }
        })
    }

    fun show(rows: List<() -> View>) {
        rowsAdapter.rows = rows
        rowsAdapter.notifyDataSetChanged()
    }

    // Follow InkScroll's e-ink behaviour: a fast flick advances by a page without an animated glide.
    override fun fling(velocityX: Int, velocityY: Int): Boolean {
        if (abs(velocityY) < Design.dp(context, InkScroll.FLICK_DP_S)) return false
        val page = (height - height / 10).coerceAtLeast(1)
        scrollBy(0, if (velocityY > 0) page else -page)
        moved = false
        cleanAfterScroll()
        return false // RecyclerView should end the drag immediately.
    }

    private fun cleanAfterScroll() {
        val generation = ++scrollGeneration
        fun afterFrame(left: Int) {
            postOnAnimation {
                if (generation != scrollGeneration || !isShown) return@postOnAnimation
                if (left > 1) afterFrame(left - 1) else {
                    PanelClean.scrolled(this)
                    invalidate()
                }
            }
        }
        afterFrame(InkScroll.SHOWN_FRAMES)
    }
}
