package com.bennyhuo.kift.debug

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.util.Locale
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/**
 * Interactive visual inspector for Kotlin/Native object memory layout:
 * - Proportional colored byte bar (Header / GC Ref / Primitive Field / Element / Padding)
 * - Exact field offset, size, type, and live value table with double-click child drill-down
 * - ExtraObjectData & live Objective-C `associatedObject_` panel (class, description, ivars)
 * - Container backing-array overhead stats and raw Hex/ASCII memory view
 */
internal class KotlinMemoryLayoutDialog(
    project: Project,
    private val debugProcess: LldbDapDebugProcess,
    initialLabel: String,
    initialTarget: String
) : DialogWrapper(project, true) {

    private data class NavEntry(val label: String, val target: String)

    private val history = ArrayDeque<NavEntry>()
    private var currentReport: KotlinMemoryLayoutReport? = null
    private var loadGeneration: Long = 0L

    private val backButton = JButton("Back", AllIcons.Actions.Back)
    private val refreshButton = JButton("Refresh", AllIcons.Actions.Refresh)
    private val copyButton = JButton("Copy Report", AllIcons.Actions.Copy)
    private val breadcrumbLabel = JBLabel()

    private val summaryTitleLabel = JBLabel().apply {
        font = font.deriveFont(Font.BOLD, font.size + 2f)
    }
    private val summaryMetaLabel = JBLabel()
    private val statusLabel = JBLabel()

    private val extraObjCPanel = JPanel(BorderLayout(JBUI.scale(6), JBUI.scale(4))).apply {
        isVisible = false
        border = JBUI.Borders.compound(
            JBUI.Borders.customLine(JBColor(Color(0xB8C7E8), Color(0x3B4E73)), 1),
            JBUI.Borders.empty(6, 10)
        )
        background = JBColor(Color(0xF3F6FD), Color(0x252D3D))
    }
    private val extraObjCHeaderLabel = JBLabel()
    private val extraObjCDescArea = JTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scale(11))
    }
    private val extraObjCIvarsModel = ObjCIvarsTableModel()
    private val extraObjCIvarsTable = JBTable(extraObjCIvarsModel).apply {
        setShowGrid(false)
        rowHeight = JBUI.scale(20)
    }
    private val extraObjCIvarsScroll = JBScrollPane(extraObjCIvarsTable).apply {
        preferredSize = Dimension(JBUI.scale(500), JBUI.scale(96))
        isVisible = false
    }

    private val containerBannerPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(2))).apply {
        isVisible = false
    }
    private val containerLabel = JBLabel()
    private val inspectBackingButton = JButton("Inspect Backing Array")

    private val barComponent = MemoryLayoutBarComponent { segIndex ->
        if (segIndex in 0 until segmentsTableModel.rowCount) {
            segmentsTable.setRowSelectionInterval(segIndex, segIndex)
            segmentsTable.scrollRectToVisible(segmentsTable.getCellRect(segIndex, 0, true))
        }
    }

    private val segmentsTableModel = SegmentsTableModel()
    private val segmentsTable = JBTable(segmentsTableModel).apply {
        selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        setShowGrid(false)
        rowHeight = JBUI.scale(24)
        autoResizeMode = JBTable.AUTO_RESIZE_LAST_COLUMN
    }

    private val hexArea = JTextArea().apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scale(12))
        border = JBUI.Borders.empty(8)
    }

    init {
        title = "Kotlin/Native Memory Layout Inspector"
        isModal = false
        setOKButtonText("Close")
        history.addLast(NavEntry(initialLabel, initialTarget))

        configureControls()
        init()
        loadEntry(history.last())
    }

    override fun createActions() = arrayOf(okAction)

    private fun configureControls() {
        backButton.addActionListener {
            if (history.size > 1) {
                history.removeLast()
                loadEntry(history.last())
            }
        }
        refreshButton.addActionListener {
            history.lastOrNull()?.let(::loadEntry)
        }
        copyButton.addActionListener {
            val report = currentReport ?: return@addActionListener
            CopyPasteManager.getInstance().setContents(
                StringSelection(KotlinMemoryLayoutReport.formatPlainTextReport(report))
            )
            statusLabel.text = "Copied layout report to clipboard."
        }
        inspectBackingButton.addActionListener {
            val backingAddr = currentReport?.containerStats?.backingAddress ?: return@addActionListener
            drillDown("backingArray", backingAddr)
        }

        segmentsTable.columnModel.getColumn(0).apply {
            minWidth = JBUI.scale(96)
            preferredWidth = JBUI.scale(116)
        }
        segmentsTable.columnModel.getColumn(1).apply {
            minWidth = JBUI.scale(52)
            preferredWidth = JBUI.scale(62)
        }
        segmentsTable.columnModel.getColumn(2).apply {
            minWidth = JBUI.scale(84)
            preferredWidth = JBUI.scale(96)
        }
        segmentsTable.columnModel.getColumn(3).apply {
            minWidth = JBUI.scale(150)
            preferredWidth = JBUI.scale(220)
        }
        segmentsTable.columnModel.getColumn(4).apply {
            minWidth = JBUI.scale(140)
            preferredWidth = JBUI.scale(210)
        }
        segmentsTable.columnModel.getColumn(5).preferredWidth = JBUI.scale(300)
        segmentsTable.setDefaultRenderer(Any::class.java, SegmentCellRenderer(segmentsTableModel))

        segmentsTable.selectionModel.addListSelectionListener { e ->
            if (!e.valueIsAdjusting) {
                barComponent.setSelectedIndex(segmentsTable.selectedRow)
            }
        }
        segmentsTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) {
                    val row = segmentsTable.selectedRow
                    val seg = segmentsTableModel.segmentAt(row) ?: return
                    val childAddr = seg.childAddress ?: return
                    drillDown(seg.name, childAddr)
                }
            }
        })

        extraObjCPanel.add(extraObjCHeaderLabel, BorderLayout.NORTH)
        val extraCenter = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            isOpaque = false
            add(extraObjCDescArea, BorderLayout.NORTH)
            add(extraObjCIvarsScroll, BorderLayout.CENTER)
        }
        extraObjCPanel.add(extraCenter, BorderLayout.CENTER)

        containerBannerPanel.add(containerLabel)
        containerBannerPanel.add(inspectBackingButton)
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            preferredSize = Dimension(JBUI.scale(1060), JBUI.scale(700))
        }

        val topBar = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            val leftButtons = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
                add(backButton)
                add(refreshButton)
                add(copyButton)
            }
            add(leftButtons, BorderLayout.WEST)
            add(breadcrumbLabel, BorderLayout.CENTER)
        }

        val headerBox = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(JPanel(BorderLayout()).apply {
                alignmentX = JComponent.LEFT_ALIGNMENT
                add(summaryTitleLabel, BorderLayout.WEST)
                add(statusLabel, BorderLayout.EAST)
            })
            add(Box.createVerticalStrut(JBUI.scale(3)))
            add(JPanel(BorderLayout()).apply {
                alignmentX = JComponent.LEFT_ALIGNMENT
                add(summaryMetaLabel, BorderLayout.WEST)
            })
            add(Box.createVerticalStrut(JBUI.scale(8)))
            add(barComponent.apply { alignmentX = JComponent.LEFT_ALIGNMENT })
            add(Box.createVerticalStrut(JBUI.scale(4)))
            add(createLegendRow().apply { alignmentX = JComponent.LEFT_ALIGNMENT })
            add(Box.createVerticalStrut(JBUI.scale(6)))
            add(extraObjCPanel.apply { alignmentX = JComponent.LEFT_ALIGNMENT })
            add(containerBannerPanel.apply { alignmentX = JComponent.LEFT_ALIGNMENT })
        }

        val north = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            add(topBar, BorderLayout.NORTH)
            add(headerBox, BorderLayout.CENTER)
        }

        val tabs = JBTabbedPane().apply {
            addTab("Fields & Offsets (double-click Ref to drill down)", JBScrollPane(segmentsTable))
            addTab("Raw Memory (Hex / ASCII)", JBScrollPane(hexArea))
        }

        root.add(north, BorderLayout.NORTH)
        root.add(tabs, BorderLayout.CENTER)
        return root
    }

    private fun createLegendRow(): JPanel {
        val panel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), 0))
        panel.add(legendChip("Header", COLOR_HEADER))
        panel.add(legendChip("Object Ref (GC)", COLOR_REF))
        panel.add(legendChip("Primitive Field", COLOR_FIELD))
        panel.add(legendChip("Array Element", COLOR_ELEMENT))
        panel.add(legendChip("Padding", COLOR_PADDING))
        return panel
    }

    private fun legendChip(label: String, color: Color): JComponent {
        val swatch = object : JComponent() {
            init {
                preferredSize = Dimension(JBUI.scale(10), JBUI.scale(10))
            }

            override fun paintComponent(g: Graphics) {
                g.color = color
                g.fillRoundRect(0, 0, width, height, 3, 3)
            }
        }
        return JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            add(swatch)
            add(JBLabel(label).apply { font = font.deriveFont(font.size - 1f) })
        }
    }

    private fun drillDown(label: String, targetAddr: String) {
        history.addLast(NavEntry(label, targetAddr))
        loadEntry(history.last())
    }

    private fun loadEntry(entry: NavEntry) {
        val generation = ++loadGeneration
        backButton.isEnabled = history.size > 1
        breadcrumbLabel.text = history.joinToString("  \u2192  ") { it.label }
        statusLabel.foreground = JBColor.GRAY
        statusLabel.text = "Inspecting ${entry.target}..."
        statusLabel.toolTipText = null
        summaryTitleLabel.text = "${entry.label} (${entry.target})"

        debugProcess.inspectKotlinMemoryLayout(entry.target).whenComplete { result, error ->
            ApplicationManager.getApplication().invokeLater({
                if (isDisposed || generation != loadGeneration) return@invokeLater
                if (error != null) {
                    renderError(entry, error.cause?.message ?: error.message ?: "Unknown debugger error.")
                    return@invokeLater
                }
                result.onSuccess { report ->
                    renderReport(report)
                }.onFailure { err ->
                    renderError(entry, err.message ?: "Failed to inspect object layout.")
                }
            }, ModalityState.any())
        }
    }

    private fun renderError(entry: NavEntry, message: String) {
        currentReport = null
        val singleLine = message.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: message
        statusLabel.foreground = JBColor(Color(0xC92A2A), Color(0xFF6B6B))
        statusLabel.text = "Error: $singleLine"
        statusLabel.toolTipText = message
        summaryMetaLabel.text = "Unable to inspect Kotlin/Native memory layout for ${entry.target}"
        barComponent.clearReport()
        segmentsTableModel.setSegments(emptyList())
        extraObjCPanel.isVisible = false
        containerBannerPanel.isVisible = false
        hexArea.text = "Failed to inspect Kotlin/Native memory layout for '${entry.target}':\n\n$message"
        hexArea.caretPosition = 0
        contentPane.revalidate()
        contentPane.repaint()
    }

    private fun renderReport(report: KotlinMemoryLayoutReport) {
        currentReport = report
        statusLabel.foreground = JBColor.GRAY
        statusLabel.text = ""
        statusLabel.toolTipText = null

        val superText = if (report.superTypeName.isNotBlank()) " : ${report.superTypeName}" else ""
        summaryTitleLabel.text = "${report.qualifiedName}$superText  @ ${report.address}"

        val gcBits = if (report.gcTagBits != 0) "  |  GC tag: 0b${report.gcTagBits.toString(2).padStart(2, '0')}" else ""
        val extraTag = if (report.hasExtraObjectData) "  |  ExtraObjectData @ ${report.extraObjectDataAddr}" else ""
        summaryMetaLabel.text =
            "Total: ${report.totalSize} B   |   Header: ${report.headerSize} B   |   " +
                "Payload: ${report.payloadSize} B   |   Padding: ${report.paddingSize} B " +
                "(${report.utilizationPercent}% used)$gcBits$extraTag"

        barComponent.setLayoutReport(report)
        segmentsTableModel.setSegments(report.segments)
        hexArea.text = KotlinMemoryLayoutReport.formatHexDump(report.rawHex, report.address)
        hexArea.caretPosition = 0

        // Render ExtraObjectData / Associated Objective-C object section.
        val assocObjC = report.associatedObjC
        if (assocObjC != null) {
            extraObjCHeaderLabel.text =
                "Associated Objective-C Object: ${assocObjC.className}  @ ${assocObjC.address}"
            extraObjCHeaderLabel.font = extraObjCHeaderLabel.font.deriveFont(Font.BOLD)
            extraObjCDescArea.text = assocObjC.description.ifBlank { "(no description)" }
            extraObjCDescArea.isVisible = assocObjC.description.isNotBlank()
            extraObjCIvarsModel.setIvars(assocObjC.ivars)
            if (assocObjC.ivars.isNotEmpty()) {
                val visibleRows = assocObjC.ivars.size.coerceIn(1, 4)
                val headerHeight = extraObjCIvarsTable.tableHeader?.preferredSize?.height ?: JBUI.scale(22)
                val scrollHeight = headerHeight + visibleRows * extraObjCIvarsTable.rowHeight + JBUI.scale(6)
                extraObjCIvarsScroll.preferredSize = Dimension(JBUI.scale(500), scrollHeight)
                extraObjCIvarsScroll.isVisible = true
            } else {
                extraObjCIvarsScroll.isVisible = false
            }
            extraObjCPanel.isVisible = true
        } else if (report.hasExtraObjectData) {
            val rawInfo = report.associatedObjectRawAddr?.let { "associatedObject_ = $it (non-ObjC / unverified pointer)" }
                ?: "No Objective-C associatedObject_ attached"
            val weakInfo = if (report.hasWeakReferenceCounter) " · WeakReferenceCounter active" else ""
            extraObjCHeaderLabel.text = "ExtraObjectData @ ${report.extraObjectDataAddr} — $rawInfo$weakInfo"
            extraObjCDescArea.isVisible = false
            extraObjCIvarsScroll.isVisible = false
            extraObjCPanel.isVisible = true
        } else {
            extraObjCPanel.isVisible = false
        }

        // Render container backing storage banner.
        val cs = report.containerStats
        if (cs != null) {
            containerLabel.text =
                "Backing Storage (${cs.kind}): ${cs.backingBytes} B @ ${cs.backingAddress}  —  " +
                    "used ${cs.usedCount} / capacity ${cs.capacity} (${cs.wastedBytes} B unused capacity)"
            containerBannerPanel.isVisible = true
        } else {
            containerBannerPanel.isVisible = false
        }

        contentPane.revalidate()
        contentPane.repaint()
    }

    private class SegmentsTableModel : AbstractTableModel() {
        private var segments: List<KotlinMemoryLayoutReport.MemorySegment> = emptyList()
        private val columns = arrayOf("Offset", "Size", "Kind", "Field / Slot", "Type", "Value")

        fun setSegments(newSegments: List<KotlinMemoryLayoutReport.MemorySegment>) {
            segments = newSegments
            fireTableDataChanged()
        }

        fun segmentAt(row: Int): KotlinMemoryLayoutReport.MemorySegment? =
            segments.getOrNull(row)

        override fun getRowCount(): Int = segments.size
        override fun getColumnCount(): Int = columns.size
        override fun getColumnName(column: Int): String = columns[column]

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val seg = segments[rowIndex]
            return when (columnIndex) {
                0 -> String.format(Locale.ROOT, "+0x%02X (+%d)", seg.offset, seg.offset)
                1 -> "${seg.size} B"
                2 -> when (seg.kind) {
                    "header" -> "Header"
                    "ref" -> "Ref (GC)"
                    "field" -> "Field"
                    "element" -> "Element"
                    "padding" -> "Padding"
                    else -> seg.kind
                }
                3 -> seg.name
                4 -> seg.typeName
                5 -> if (seg.childAddress != null) "${seg.value}  @ ${seg.childAddress}" else seg.value
                else -> ""
            }
        }
    }

    private class SegmentCellRenderer(private val model: SegmentsTableModel) : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: javax.swing.JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): java.awt.Component {
            val comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            val seg = model.segmentAt(row)
            if (!isSelected && seg != null) {
                foreground = when {
                    seg.kind == "padding" -> JBColor(Color(0x9A6700), Color(0xE0A84B))
                    column == 5 && seg.childAddress != null -> JBColor(Color(0x1F57C3), Color(0x7AB0FF))
                    else -> table.foreground
                }
            }
            if (column == 0 || column == 1) {
                font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
            }
            return comp
        }
    }

    private class ObjCIvarsTableModel : AbstractTableModel() {
        private var ivars: List<KotlinMemoryLayoutReport.ObjCIvarInfo> = emptyList()
        private val columns = arrayOf("ObjC Ivar / Property", "Type", "Value")

        fun setIvars(list: List<KotlinMemoryLayoutReport.ObjCIvarInfo>) {
            ivars = list
            fireTableDataChanged()
        }

        override fun getRowCount(): Int = ivars.size
        override fun getColumnCount(): Int = columns.size
        override fun getColumnName(column: Int): String = columns[column]
        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val iv = ivars[rowIndex]
            return when (columnIndex) {
                0 -> iv.name
                1 -> iv.type
                2 -> iv.value
                else -> ""
            }
        }
    }

    /**
     * Proportional byte-map bar showing header, fields, GC references, and padding holes.
     */
    private class MemoryLayoutBarComponent(
        private val onSelectSegment: (Int) -> Unit
    ) : JComponent() {
        private var report: KotlinMemoryLayoutReport? = null
        private var selectedIndex: Int = -1
        private var hoveredIndex: Int = -1
        private var segmentRects: List<IntRange> = emptyList()

        init {
            preferredSize = Dimension(JBUI.scale(860), JBUI.scale(48))
            minimumSize = Dimension(JBUI.scale(300), JBUI.scale(48))
            maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(52))
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)

            addMouseMotionListener(object : MouseMotionAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    val idx = findSegmentAt(e.x)
                    if (idx != hoveredIndex) {
                        hoveredIndex = idx
                        val seg = report?.segments?.getOrNull(idx)
                        toolTipText = if (seg != null) {
                            "[+0x%02X..+0x%02X) %s (%s, %d B) = %s".format(
                                Locale.ROOT, seg.offset, seg.endOffset, seg.name, seg.typeName, seg.size, seg.value
                            )
                        } else {
                            null
                        }
                        repaint()
                    }
                }
            })
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    val idx = findSegmentAt(e.x)
                    if (idx >= 0) {
                        selectedIndex = idx
                        onSelectSegment(idx)
                        repaint()
                    }
                }

                override fun mouseExited(e: MouseEvent) {
                    hoveredIndex = -1
                    repaint()
                }
            })
        }

        fun setLayoutReport(newReport: KotlinMemoryLayoutReport) {
            report = newReport
            selectedIndex = -1
            hoveredIndex = -1
            repaint()
        }

        fun clearReport() {
            report = null
            selectedIndex = -1
            hoveredIndex = -1
            segmentRects = emptyList()
            toolTipText = null
            repaint()
        }

        fun setSelectedIndex(index: Int) {
            selectedIndex = index
            repaint()
        }

        private fun findSegmentAt(x: Int): Int {
            for ((i, range) in segmentRects.withIndex()) {
                if (x in range) return i
            }
            return -1
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val rep = report ?: return
            val total = rep.totalSize.coerceAtLeast(1)
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

            val padX = JBUI.scale(2)
            val barY = JBUI.scale(16)
            val barH = JBUI.scale(26)
            val barW = (width - padX * 2).coerceAtLeast(1)

            // Draw byte offset ruler labels above the bar.
            g2.font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.scale(10))
            g2.color = JBColor.GRAY
            g2.drawString("+0", padX, JBUI.scale(11))
            val endText = "+$total B"
            val endW = g2.fontMetrics.stringWidth(endText)
            g2.drawString(endText, (padX + barW - endW).coerceAtLeast(padX + 24), JBUI.scale(11))

            val rects = ArrayList<IntRange>(rep.segments.size)
            for ((idx, seg) in rep.segments.withIndex()) {
                val x0 = padX + ((seg.offset.toLong() * barW) / total).toInt()
                val x1 = padX + ((seg.endOffset.toLong() * barW) / total).toInt().coerceAtLeast(x0 - padX + 3)
                val segW = (x1 - x0).coerceAtLeast(3)
                rects.add(x0 until (x0 + segW))

                val baseColor = when (seg.kind) {
                    "header" -> COLOR_HEADER
                    "ref" -> COLOR_REF
                    "field" -> COLOR_FIELD
                    "element" -> COLOR_ELEMENT
                    "padding" -> COLOR_PADDING
                    else -> COLOR_FIELD
                }
                g2.color = if (idx == hoveredIndex) baseColor.brighter() else baseColor
                g2.fillRect(x0, barY, segW, barH)

                g2.color = if (idx == selectedIndex) JBColor.WHITE else JBColor(Color(0xFFFFFF), Color(0x1E1F22))
                g2.drawRect(x0, barY, segW - 1, barH - 1)

                if (segW >= JBUI.scale(40)) {
                    g2.color = Color.WHITE
                    val label = if (seg.kind == "padding") "${seg.size}B" else seg.name
                    val fm = g2.fontMetrics
                    val clipped = if (fm.stringWidth(label) <= segW - 6) label else label.take(maxOf(1, (segW - 12) / 7)) + "…"
                    g2.drawString(clipped, x0 + 4, barY + (barH + fm.ascent - fm.descent) / 2)
                }
            }
            segmentRects = rects
            g2.dispose()
        }
    }

    private companion object {
        private val COLOR_HEADER = JBColor(Color(0x3B5BDB), Color(0x4C6EF5))
        private val COLOR_REF = JBColor(Color(0x7950F2), Color(0x9775FA))
        private val COLOR_FIELD = JBColor(Color(0x0CA678), Color(0x20C997))
        private val COLOR_ELEMENT = JBColor(Color(0x1C7ED6), Color(0x339AF0))
        private val COLOR_PADDING = JBColor(Color(0xE67700), Color(0xFAB005))
    }
}
