package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.content.Context
import android.graphics.ColorFilter
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams
import android.widget.FrameLayout
import androidx.annotation.ColorInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidColorFilter
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.children
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.viewpager.widget.ViewPager
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderItem
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.ocr.OcrViewport
import eu.kanade.tachiyomi.ui.reader.setting.GeneralSettings
import eu.kanade.tachiyomi.ui.reader.viewer.LocalPageColorFilter
import eu.kanade.tachiyomi.ui.reader.viewer.PagedSettings
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView.ZoomStartPosition
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.collectChanges
import eu.kanade.tachiyomi.ui.reader.viewer.mouseWheelInput
import eu.kanade.tachiyomi.ui.reader.viewer.position
import eu.kanade.tachiyomi.util.view.isVisibleOnScreen
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import mihon.app.di.appGraph
import tachiyomi.core.common.util.system.logcat
import kotlin.math.min

/**
 * Implementation of a [Viewer] to display pages with a [ViewPager].
 */
@Suppress("LeakingThis")
abstract class PagerViewer(
    val activity: ReaderActivity,
    // KMK -->
    @ColorInt private val seedColor: Int? = null,
    // KMK <--
) : Viewer {

    val graph by lazy { activity.appGraph }
    val downloadManager by lazy { graph.downloadManager }

    val scope = MainScope()

    /**
     * View pager used by this viewer. It's abstract to implement L2R, R2L and vertical pagers on
     * top of this class.
     */
    val pager = createPager()

    private val settingsViewModel = activity.settingsViewModel

    /**
     * Settings every paged viewer uses, like scale mode on images or tap zones.
     */
    val paged: PagedSettings
        get() = settingsViewModel.paged.value

    /**
     * Settings only the pager viewers use, like splitting double pages.
     */
    val simplePaged: SimplePagedSettings
        get() = settingsViewModel.simplePaged.value

    /**
     * Settings shared by every viewer, like allow taps or page transitions.
     */
    val general: GeneralSettings
        get() = settingsViewModel.general.value

    val imageZoomType: ZoomStartPosition
        get() = paged.page.zoomStart.position(
            auto = when (this) {
                is L2RPagerViewer -> ZoomStartPosition.LEFT
                is R2LPagerViewer -> ZoomStartPosition.RIGHT
                else -> ZoomStartPosition.CENTER
            },
        )

    // KUN -->
    /**
     * SY: the runtime half of the dual page engine, until step 4 rebuilds it. `doublePages` starts
     * from the layout preference and the activity flips it (bottom-bar layout toggle, orientation
     * in automatic mode, "split wide pages"); `shiftDoublePage` is the pairing parity the activity
     * computes on chapter load and the adapter consumes. [autoDoublePages] and
     * [invertDoublePages] are pure functions of the preference, as they were.
     */
    var doublePages: Boolean = simplePaged.doublePages
        set(value) {
            field = value
            if (!value) {
                shiftDoublePage = false
            }
        }

    var shiftDoublePage: Boolean = false

    val autoDoublePages: Boolean
        get() = simplePaged.autoDoublePages

    val invertDoublePages: Boolean
        get() = simplePaged.invertDoublePages
    // KUN <--

    private val pagerItems = PagerItems(isReversed = this is R2LPagerViewer)

    // KUN --> the fork's slots are pairs of pages, see [PagerJoinedItems]
    private val joinedItems = PagerJoinedItems(this, pagerItems)
    // KUN <--

    /**
     * Adapter of the pager.
     */
    private val adapter = PagerViewerAdapter(
        this,
        // KUN -->
        joinedItems,
        // KMK -->
        seedColor = seedColor,
        // KMK <--
        // KUN <--
    )

    private val tracker = PagerPageTracker(activity, joinedItems, ::setChaptersInternal) { page, forward ->
        getPageHolder(page)?.onPageSelected(forward)
    }

    // SY -->
    /** The item the pager is on: the first page of its slot when the slot holds a pair. */
    val currentPage: ReaderItem?
        get() = tracker.currentPage
    // SY <--

    private val pagerListener = object : ViewPager.SimpleOnPageChangeListener() {
        override fun onPageSelected(position: Int) {
            // SY -->
            if (pager.isRestoring) return
            // SY <--
            if (!activity.isScrollingThroughPages) {
                activity.hideMenu()
            }
            tracker.onPageChange(position)
        }

        override fun onPageScrollStateChanged(state: Int) {
            tracker.isIdle = state == ViewPager.SCROLL_STATE_IDLE
        }
    }

    init {
        pager.isVisible = false // Don't layout the pager yet
        pager.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        pager.isFocusable = false
        pager.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        pager.offscreenPageLimit = 1
        pager.id = R.id.reader_pager
        pager.adapter = adapter
        pager.addOnPageChangeListener(pagerListener)
        pager.tapListener = tap@{ event ->
            // KUN -->
            // A single tap that lands on an OCR block looks the word up and consumes the tap (only
            // while the overlay is on); a miss falls through to the normal navigation below.
            val ocrItem = joinedItems.items.getOrNull(pager.currentItem)
            val ocrFirstPage = ocrItem?.first as? ReaderPage
            val ocrSecondPage = ocrItem?.second as? ReaderPage
            if (ocrFirstPage != null &&
                activity.onPageSingleTap(
                    ocrFirstPage,
                    ocrSecondPage,
                    activity.toOverlayPoint(pager, event.x, event.y),
                )
            ) {
                return@tap
            }
            // KUN <--
            val viewPosition = IntArray(2)
            pager.getLocationOnScreen(viewPosition)
            val viewPositionRelativeToWindow = IntArray(2)
            pager.getLocationInWindow(viewPositionRelativeToWindow)
            val pos = Offset(
                (event.rawX - viewPosition[0] + viewPositionRelativeToWindow[0]) / pager.width,
                (event.rawY - viewPosition[1] + viewPositionRelativeToWindow[1]) / pager.height,
            )
            activity.onViewerTap(pos)
        }
        pager.longTapListener = f@{ event ->
            if (activity.viewModel.state.value.menuVisible || general.longTapEnabled) {
                val item = joinedItems.items.getOrNull(pager.currentItem)
                val firstPage = item?.first as? ReaderPage
                val secondPage = item?.second as? ReaderPage
                if (firstPage is ReaderPage) {
                    // KUN -->
                    activity.onPageLongTap(
                        firstPage,
                        secondPage,
                        activity.toOverlayPoint(pager, event.x, event.y),
                    )
                    // KUN <--
                    return@f true
                }
            }
            false
        }

        settingsViewModel.general.collectChanges(scope) { old, new ->
            if (old != null && old.theme != new.theme) {
                refreshAdapter()
            }
        }
        settingsViewModel.simplePaged.collectChanges(scope) { old, new ->
            if (old != null) {
                refreshAdapter()
            }
            if (old?.dualPageSplit != new.dualPageSplit && !new.dualPageSplit) {
                cleanupPageSplit()
            }
            // KUN -->
            // SY: a layout change re-pairs the pages, as `PagerConfig`'s pageLayout listener did.
            if (old != null && old.pageLayout != new.pageLayout) {
                if (!new.autoDoublePages) {
                    doublePages = new.doublePages
                }
                activity.reloadChapters(new.doublePages)
            }
            // KUN <--
        }
        settingsViewModel.paged.collectChanges(scope) { old, new ->
            if (old != null && old.page != new.page) {
                refreshAdapter()
            }
        }
    }

    override fun destroy() {
        super.destroy()
        scope.cancel()
    }

    /**
     * Creates a new ViewPager.
     */
    abstract fun createPager(): Pager

    /** The page images' colours, for holders made later - see [LocalPageColorFilter]. */
    var pageColorFilter: ColorFilter? = null
        private set

    @Composable
    override fun Content(modifier: Modifier) {
        val filter = LocalPageColorFilter.current
        val pageFilter = remember(filter) { filter?.asAndroidColorFilter() }
        SideEffect {
            pageColorFilter = pageFilter
            // The pager keeps every page it holds as a child.
            pager.children.filterIsInstance<PagerPageHolder>().forEach { it.pageColorFilter = pageFilter }
        }
        AndroidView(
            factory = { context -> DisallowInterceptBarrier(context).apply { addView(pager) } },
            modifier = modifier.mouseWheelInput(this),
        )
    }

    override fun zoomBy(factor: Float, focus: Offset) {
        val holder = (tracker.currentPage as? ReaderPage)?.let(::getPageHolder) ?: return
        holder.zoomBy(
            factor = factor,
            x = focus.x + pager.scrollX - holder.left,
            y = focus.y + pager.scrollY - holder.top,
        )
    }

    /**
     * Returns the PagerPageHolder for the provided page
     */
    private fun getPageHolder(page: ReaderPage): PagerPageHolder? =
        pager.children
            .filterIsInstance<PagerPageHolder>()
            // KUN --> `it.item` is a pair, so the page can be either half (upstream: `it.item == page`) KUN <--
            .firstOrNull { it.item.first == page || it.item.second == page }

    // KUN -->
    private val ocrViewportRef by lazy {
        SsivOcrViewport(activity, ::ocrVisibleHolders)
    }

    override fun ocrViewport(): OcrViewport? = ocrViewportRef

    /** Holder of the currently selected item, for the OCR viewport. */
    private fun ocrCurrentHolder(): PagerPageHolder? =
        (joinedItems.items.getOrNull(pager.currentItem)?.first as? ReaderPage)?.let(::getPageHolder)

    /**
     * Every pager holder laid out on screen, current page first. During a slide this is both the
     * outgoing and the incoming page, so the OCR overlay maps and draws the incoming page's boxes
     * as it slides in instead of only once the pager settles.
     */
    private fun ocrVisibleHolders(): List<PagerPageHolder> {
        val holders = pager.children
            .filterIsInstance<PagerPageHolder>()
            .filter { it.isVisibleOnScreen() }
            .toList()
        val current = ocrCurrentHolder() ?: return holders
        return listOf(current) + holders.filter { it !== current }
    }
    // KUN <--

    /**
     * Called when a new page (either a [ReaderPage] or [ChapterTransition]) is marked as active
     */
    fun onPageChange(position: Int) {
        tracker.onPageChange(position)
    }

    /**
     * Tells this viewer to set the given [chapters] as active. If the pager is currently idle,
     * it sets the chapters immediately, otherwise they are saved and set when it becomes idle.
     */
    override fun setChapters(chapters: ViewerChapters) {
        tracker.setChapters(chapters)
    }

    /**
     * Sets the active [chapters] on this pager.
     */
    internal fun setChaptersInternal(chapters: ViewerChapters) {
        // Remove listener so the change in item doesn't trigger it
        // since we're about to change the size of the items
        // If we don't the size change could put us on a new chapter
        pager.removeOnPageChangeListener(pagerListener)

        // KUN -->
        // The slot holds a pair, so the transition is its first item (upstream: the item itself is the transition).
        val forceTransition = general.alwaysShowChapterTransition ||
            adapter.items.getOrNull(pager.currentItem)?.first is ChapterTransition
        // KUN <--
        adapter.setChapters(chapters, forceTransition)

        // Layout the pager once a chapter is being set
        if (pager.isGone) {
            logcat { "Pager first layout" }
            val pages = chapters.currChapter.pages ?: return
            moveToPage(pages[min(chapters.currChapter.requestedPage, pages.lastIndex)])
            pager.isVisible = true
        }

        pager.addOnPageChangeListener(pagerListener)
        // Since we removed the listener while shifting,
        // Manually call onPageChange to update the UI
        onPageChange(pager.currentItem)
    }

    /**
     * Tells this viewer to move to the given [page].
     */
    override fun moveToPage(page: ReaderPage) {
        // KUN -->
        // The pager's slots are pairs, so the page is in a slot's first or second half (upstream:
        // `items.indexOf(page)`).
        val position = adapter.items.indexOfFirst { it.first == page || it.second == page }
        // KUN <--
        if (position != -1) {
            val currentPosition = pager.currentItem
            pager.setCurrentItem(position, true)
            // manually call onPageChange since ViewPager listener is not triggered in this case
            if (currentPosition == position) {
                onPageChange(position)
            } else {
                // KUN -->
                // SY: kept from the pre-port pager. It is pair-aware, so the page count shows the slot's second
                // page; with a double shift onPageChange is not called (it shouldn't be), so this is what
                // updates the UI.
                val joinedItem = adapter.items.firstOrNull { it.first == page || it.second == page }
                activity.onPageSelected(
                    joinedItem?.first as? ReaderPage ?: page,
                    joinedItem?.second != null,
                )
                // KUN <--
            }
        } else {
            logcat { "Page $page not found in adapter" }
        }
    }

    /**
     * Whether pages run right to left, so moving forward goes left.
     */
    protected open val isReversed = false

    override fun moveForward() = if (isReversed) moveLeft() else moveRight()

    override fun moveBackward() = if (isReversed) moveRight() else moveLeft()

    // KMK -->
    /**
     * Pans to the top of the page or if already on the top moves to the previous page.
     */
    override fun moveUp() {
        val holder = (currentPage as? ReaderPage)?.let(::getPageHolder)
        if (holder != null && holder.canPanUp()) {
            holder.panUp()
        } else {
            moveBackward()
        }
    }

    /**
     * Pans to the bottom of the page or if already on the bottom moves to the next page.
     */
    override fun moveDown() {
        val holder = (currentPage as? ReaderPage)?.let(::getPageHolder)
        if (holder != null && holder.canPanDown()) {
            holder.panDown()
        } else {
            moveForward()
        }
    }
    // KMK <--

    /**
     * Moves to the page at the right.
     */
    private fun moveRight() {
        if (pager.currentItem != adapter.count - 1) {
            val holder = (currentPage as? ReaderPage)?.let(::getPageHolder)
            if (holder != null && paged.navigateToPan && holder.canPanRight()) {
                holder.panRight()
            } else {
                pager.setCurrentItem(pager.currentItem + 1, general.usePageTransitions)
            }
        }
    }

    /**
     * Moves to the page at the left.
     */
    private fun moveLeft() {
        if (pager.currentItem != 0) {
            val holder = (currentPage as? ReaderPage)?.let(::getPageHolder)
            if (holder != null && paged.navigateToPan && holder.canPanLeft()) {
                holder.panLeft()
            } else {
                pager.setCurrentItem(pager.currentItem - 1, general.usePageTransitions)
            }
        }
    }

    /**
     * Resets the adapter in order to recreate all the views. Used when a image configuration is
     * changed.
     */
    private fun refreshAdapter() {
        val currentItem = pager.currentItem
        adapter.refresh()
        pager.adapter = adapter
        pager.setCurrentItem(currentItem, false)
    }

    fun onPageSplit(currentPage: ReaderPage, newPage: InsertPage) {
        activity.runOnUiThread {
            // Need to insert on UI thread else images will go blank
            adapter.onPageSplit(currentPage, newPage)
        }
    }

    private fun cleanupPageSplit() {
        adapter.cleanupPageSplit()
    }

    // SY -->
    fun updateShifting(page: ReaderPage? = null) {
        joinedItems.pageToShift = page
            ?: joinedItems.items.getOrNull(pager.currentItem)?.first as? ReaderPage
    }

    fun splitDoublePages(currentPage: ReaderPage) {
        adapter.splitDoublePages(currentPage)
    }

    fun getShiftedPage(): ReaderPage? = joinedItems.pageToShift
    // SY <--
}

/**
 * Keeps [requestDisallowInterceptTouchEvent] from reaching Compose. Its interop filter cancels the
 * gesture when a child re-allows intercepting mid-drag, which stops a zoomed page from handing the
 * drag to the pager at its edge.
 */
private class DisallowInterceptBarrier(context: Context) : FrameLayout(context) {
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit
}
