package com.example.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Helper to construct sleek, modern Lucide-style stroke-based outline ImageVectors on a 24x24 viewport.
 * Uses uniform stroke width with rounded line caps and rounded line joins for a premium, unified aesthetic.
 */
private fun outlineIcon(
    name: String,
    strokeWidth: Float = 2f,
    block: PathBuilder.() -> Unit
): ImageVector {
    val builder = PathBuilder()
    builder.block()
    return ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).addPath(
        pathData = builder.nodes,
        stroke = SolidColor(Color.White),
        strokeLineWidth = strokeWidth,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round
    ).build()
}

/** Draws a rounded rectangle path */
private fun PathBuilder.roundedRect(x: Float, y: Float, w: Float, h: Float, r: Float) {
    moveTo(x + r, y)
    lineTo(x + w - r, y)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x + w, y + r)
    lineTo(x + w, y + h - r)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x + w - r, y + h)
    lineTo(x + r, y + h)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x, y + h - r)
    lineTo(x, y + r)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x + r, y)
    close()
}

/** Draws a circular path */
private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
    moveTo(cx - r, cy)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, cx + r, cy)
    arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, cx - r, cy)
    close()
}

/** Draws a circular dot with round stroke cap */
private fun PathBuilder.dot(cx: Float, cy: Float) {
    moveTo(cx, cy)
    lineTo(cx + 0.01f, cy)
}

/**
 * Centralized, premium Lucide-style outline iconography system for Keepwise.
 * Enforces uniform 2dp stroke geometry, clean contours, elegant restrained silhouettes,
 * and zero filled/emoji platform clutter across all screens.
 */
object KeepwiseIcons {

    // ==========================================
    // 1. Main Bottom Navigation (Lucide Style)
    // ==========================================

    // Overview: Sleek, balanced Lucide-style modular dashboard outline (24x24 viewport)
    val Overview: ImageVector = outlineIcon("LayoutDashboard") {
        roundedRect(3f, 3f, 7f, 9f, 1.5f)
        roundedRect(14f, 3f, 7f, 5f, 1.5f)
        roundedRect(3f, 15f, 7f, 6f, 1.5f)
        roundedRect(14f, 11f, 7f, 10f, 1.5f)
    }

    // Items: Lucide Package (3D isometric box with fold seams)
    val Items: ImageVector = outlineIcon("Package") {
        moveTo(12f, 2.5f)
        lineTo(19f, 6.5f)
        arcTo(1.5f, 1.5f, 0f, false, true, 20f, 7.8f)
        lineTo(20f, 16.2f)
        arcTo(1.5f, 1.5f, 0f, false, true, 19f, 17.5f)
        lineTo(12f, 21.5f)
        arcTo(1.5f, 1.5f, 0f, false, true, 11f, 21.5f)
        lineTo(4f, 17.5f)
        arcTo(1.5f, 1.5f, 0f, false, true, 3f, 16.2f)
        lineTo(3f, 7.8f)
        arcTo(1.5f, 1.5f, 0f, false, true, 4f, 6.5f)
        lineTo(11f, 2.5f)
        arcTo(1.5f, 1.5f, 0f, false, true, 12f, 2.5f)
        close()
        // Internal box seams
        moveTo(3.5f, 7.2f)
        lineTo(11.5f, 12f)
        lineTo(19.5f, 7.2f)
        moveTo(11.5f, 12f)
        lineTo(11.5f, 21.5f)
    }

    // Dates: Lucide CalendarDays (calendar outline, 2 pins, header seam, day dots)
    val Dates: ImageVector = outlineIcon("CalendarDays") {
        roundedRect(3f, 4f, 18f, 17f, 2f)
        // Top pins
        moveTo(8f, 2f); lineTo(8f, 6f)
        moveTo(16f, 2f); lineTo(16f, 6f)
        // Header line
        moveTo(3f, 10f); lineTo(21f, 10f)
        // Day dots
        dot(8f, 14f)
        dot(12f, 14f)
        dot(16f, 14f)
        dot(8f, 17.5f)
        dot(12f, 17.5f)
        dot(16f, 17.5f)
    }

    // More: Lucide Menu / Ellipsis (clean 3 rounded horizontal lines)
    val More: ImageVector = outlineIcon("Menu") {
        moveTo(4f, 6f); lineTo(20f, 6f)
        moveTo(4f, 12f); lineTo(20f, 12f)
        moveTo(4f, 18f); lineTo(20f, 18f)
    }

    // Ellipsis / MoreHoriz (3 horizontal dots)
    val MoreOptions: ImageVector = outlineIcon("Ellipsis") {
        dot(5f, 12f)
        dot(12f, 12f)
        dot(19f, 12f)
    }

    // ==========================================
    // 2. More & Settings Hub Destinations
    // ==========================================

    // Notifications: Lucide Bell (flared contour bell with clapper)
    val Notifications: ImageVector = outlineIcon("Bell") {
        moveTo(6f, 8f)
        arcTo(6f, 6f, 0f, false, true, 18f, 8f)
        lineTo(18f, 14f)
        lineTo(20f, 17f)
        lineTo(4f, 17f)
        lineTo(6f, 14f)
        close()
        // Clapper
        moveTo(10.3f, 20f)
        arcTo(1.7f, 1.7f, 0f, false, false, 13.7f, 20f)
    }

    // Settings: Lucide SlidersHorizontal (3 refined horizontal adjuster rails)
    val Settings: ImageVector = outlineIcon("SlidersHorizontal") {
        // Rail 1
        moveTo(3f, 5f); lineTo(9f, 5f)
        moveTo(13f, 5f); lineTo(21f, 5f)
        moveTo(11f, 3f); lineTo(11f, 7f)
        // Rail 2
        moveTo(3f, 12f); lineTo(13f, 12f)
        moveTo(17f, 12f); lineTo(21f, 12f)
        moveTo(15f, 10f); lineTo(15f, 14f)
        // Rail 3
        moveTo(3f, 19f); lineTo(7f, 19f)
        moveTo(11f, 19f); lineTo(21f, 19f)
        moveTo(9f, 17f); lineTo(9f, 21f)
    }

    // Documents: Lucide Folder (sleek tabbed document folder)
    val Documents: ImageVector = outlineIcon("Folder") {
        moveTo(4f, 20f)
        arcTo(2f, 2f, 0f, false, true, 2f, 18f)
        lineTo(2f, 6f)
        arcTo(2f, 2f, 0f, false, true, 4f, 4f)
        lineTo(9f, 4f)
        arcTo(1f, 1f, 0f, false, true, 9.8f, 4.6f)
        lineTo(11.2f, 6.4f)
        arcTo(1f, 1f, 0f, false, false, 12f, 7f)
        lineTo(20f, 7f)
        arcTo(2f, 2f, 0f, false, true, 22f, 9f)
        lineTo(22f, 18f)
        arcTo(2f, 2f, 0f, false, true, 20f, 20f)
        close()
    }

    // Backup & Restore: Lucide CloudUpload (sleek cloud outline with upward arrow)
    val BackupRestore: ImageVector = outlineIcon("CloudUpload") {
        moveTo(12f, 13f)
        lineTo(12f, 21f)
        moveTo(8f, 17f)
        lineTo(12f, 13f)
        lineTo(16f, 17f)
        moveTo(4f, 14.9f)
        arcTo(7f, 7f, 0f, isMoreThanHalf = true, isPositiveArc = true, 15.7f, 8f)
        lineTo(17.5f, 8f)
        arcTo(4.5f, 4.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 20f, 16.2f)
    }

    // About Keepwise: Lucide Info (circle, stem, dot)
    val About: ImageVector = outlineIcon("Info") {
        circle(12f, 12f, 9.5f)
        moveTo(12f, 11f); lineTo(12f, 17f)
        dot(12f, 7.5f)
    }

    // Updates / Download: Lucide Download (tray + downward arrow)
    val Updates: ImageVector = outlineIcon("Download") {
        moveTo(21f, 15f)
        lineTo(21f, 19f)
        arcTo(2f, 2f, 0f, false, true, 19f, 21f)
        lineTo(5f, 21f)
        arcTo(2f, 2f, 0f, false, true, 3f, 19f)
        lineTo(3f, 15f)
        moveTo(7f, 10f)
        lineTo(12f, 15f)
        lineTo(17f, 10f)
        moveTo(12f, 15f)
        lineTo(12f, 3f)
    }

    // ==========================================
    // 3. Common Action Controls
    // ==========================================

    // Add: Lucide Plus (clean geometric plus)
    val Add: ImageVector = outlineIcon("Plus") {
        moveTo(5f, 12f); lineTo(19f, 12f)
        moveTo(12f, 5f); lineTo(12f, 19f)
    }

    // Search: Lucide Search (lens circle with angled handle)
    val Search: ImageVector = outlineIcon("Search") {
        circle(10.5f, 10.5f, 7f)
        moveTo(15.5f, 15.5f); lineTo(20.5f, 20.5f)
    }

    // Edit: Lucide Pencil (restrained angled pencil)
    val Edit: ImageVector = outlineIcon("Pencil") {
        moveTo(17f, 3f)
        lineTo(21f, 7f)
        lineTo(7.5f, 20.5f)
        lineTo(3f, 21f)
        lineTo(3.5f, 16.5f)
        close()
        moveTo(14.5f, 5.5f); lineTo(18.5f, 9.5f)
    }

    // Delete: Lucide Trash2 (recessed lid handle with vertical fluting)
    val Delete: ImageVector = outlineIcon("Trash2") {
        moveTo(3f, 6f); lineTo(21f, 6f)
        moveTo(9f, 6f); lineTo(9f, 3.5f); arcTo(1f, 1f, 0f, false, true, 10f, 2.5f); lineTo(14f, 2.5f); arcTo(1f, 1f, 0f, false, true, 15f, 3.5f); lineTo(15f, 6f)
        moveTo(5.5f, 6f); lineTo(6.2f, 19.2f); arcTo(2f, 2f, 0f, false, false, 8.2f, 21f); lineTo(15.8f, 21f); arcTo(2f, 2f, 0f, false, false, 17.8f, 19.2f); lineTo(18.5f, 6f)
        moveTo(10f, 10.5f); lineTo(10f, 16.5f)
        moveTo(14f, 10.5f); lineTo(14f, 16.5f)
    }

    // Back: Lucide ArrowLeft (restrained arrow with horizontal stem)
    val ArrowBack: ImageVector = outlineIcon("ArrowLeft") {
        moveTo(19f, 12f); lineTo(5f, 12f)
        moveTo(11f, 6f); lineTo(5f, 12f); lineTo(11f, 18f)
    }

    // Close: Lucide X (sharp diagonal cross)
    val Close: ImageVector = outlineIcon("X") {
        moveTo(6f, 6f); lineTo(18f, 18f)
        moveTo(18f, 6f); lineTo(6f, 18f)
    }
    val Clear: ImageVector get() = Close

    // Filter: Lucide ListFilter (3 horizontal tapering lines)
    val Filter: ImageVector = outlineIcon("ListFilter") {
        moveTo(3f, 6f); lineTo(21f, 6f)
        moveTo(6f, 12f); lineTo(18f, 12f)
        moveTo(10f, 18f); lineTo(14f, 18f)
    }

    // Sort: Lucide ArrowUpDown (opposing vertical arrows)
    val Sort: ImageVector = outlineIcon("ArrowUpDown") {
        moveTo(7f, 20f); lineTo(7f, 4f); lineTo(4f, 7f); moveTo(7f, 4f); lineTo(10f, 7f)
        moveTo(17f, 4f); lineTo(17f, 20f); lineTo(14f, 17f); moveTo(17f, 20f); lineTo(20f, 17f)
    }

    // Chevron / Carets
    val ChevronLeft: ImageVector = outlineIcon("ChevronLeft") {
        moveTo(15f, 6f); lineTo(9f, 12f); lineTo(15f, 18f)
    }
    val ChevronRight: ImageVector = outlineIcon("ChevronRight") {
        moveTo(9f, 6f); lineTo(15f, 12f); lineTo(9f, 18f)
    }
    val ChevronDown: ImageVector = outlineIcon("ChevronDown") {
        moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f)
    }
    val ChevronUp: ImageVector = outlineIcon("ChevronUp") {
        moveTo(6f, 15f); lineTo(12f, 9f); lineTo(18f, 15f)
    }

    // No Warranty / Neutral: Lucide MinusCircle
    val NoWarrantyCircle: ImageVector = outlineIcon("MinusCircle") {
        circle(12f, 12f, 9.5f)
        moveTo(8f, 12f); lineTo(16f, 12f)
    }

    // Network / Signal: Lucide Signal / Wireless transfer
    val NetworkSignal: ImageVector = outlineIcon("NetworkSignal") {
        moveTo(2f, 20f); lineTo(2f, 19f)
        moveTo(7f, 20f); lineTo(7f, 15f)
        moveTo(12f, 20f); lineTo(12f, 10f)
        moveTo(17f, 20f); lineTo(17f, 5f)
        moveTo(22f, 20f); lineTo(22f, 3f)
    }

    // Receipt / Invoice: Lucide ReceiptText
    val ReceiptDocument: ImageVector = outlineIcon("ReceiptText") {
        moveTo(4f, 3f); lineTo(4f, 21f); lineTo(6.5f, 19.5f); lineTo(9f, 21f); lineTo(12f, 19.5f); lineTo(15f, 21f); lineTo(17.5f, 19.5f); lineTo(20f, 21f); lineTo(20f, 3f); lineTo(4f, 3f)
        moveTo(8f, 8f); lineTo(16f, 8f)
        moveTo(8f, 12f); lineTo(16f, 12f)
        moveTo(8f, 16f); lineTo(12.5f, 16f)
    }

    // Manual / Guide: Lucide BookOpen
    val ManualBook: ImageVector = outlineIcon("BookOpen") {
        moveTo(2f, 4.5f); lineTo(9f, 4.5f); arcTo(3f, 3f, 0f, false, true, 12f, 7.5f); lineTo(12f, 20f); arcTo(2.5f, 2.5f, 0f, false, false, 9.5f, 17.5f); lineTo(2f, 17.5f); close()
        moveTo(22f, 4.5f); lineTo(15f, 4.5f); arcTo(3f, 3f, 0f, false, false, 12f, 7.5f); lineTo(12f, 20f); arcTo(2.5f, 2.5f, 0f, false, true, 14.5f, 17.5f); lineTo(22f, 17.5f); close()
    }

    // Share: Lucide Share2 (3 network nodes connected by lines)
    val Share: ImageVector = outlineIcon("Share2") {
        circle(18f, 5f, 2.5f)
        circle(6f, 12f, 2.5f)
        circle(18f, 19f, 2.5f)
        moveTo(8.5f, 10.7f); lineTo(15.5f, 6.3f)
        moveTo(8.5f, 13.3f); lineTo(15.5f, 17.7f)
    }

    // Save: Lucide Check
    val Save: ImageVector = outlineIcon("Save") {
        moveTo(4f, 12.5f); lineTo(9.5f, 18f); lineTo(20f, 6.5f)
    }

    // Refresh: Lucide RefreshCw
    val RefreshAction: ImageVector = outlineIcon("RefreshCw") {
        moveTo(21f, 12f); arcTo(9f, 9f, 0f, false, true, 4.5f, 16.5f)
        moveTo(4.5f, 16.5f); lineTo(4.5f, 21f); moveTo(4.5f, 16.5f); lineTo(9f, 16.5f)
        moveTo(3f, 12f); arcTo(9f, 9f, 0f, false, true, 19.5f, 7.5f)
        moveTo(19.5f, 7.5f); lineTo(19.5f, 3f); moveTo(19.5f, 7.5f); lineTo(15f, 7.5f)
    }

    // Attach File: Lucide Paperclip
    val AttachFile: ImageVector = outlineIcon("Paperclip") {
        moveTo(13.2f, 7.8f); lineTo(8.5f, 12.5f)
        arcTo(2.8f, 2.8f, 0f, false, false, 12.5f, 16.5f)
        lineTo(17.2f, 11.8f)
        arcTo(4.2f, 4.2f, 0f, false, false, 11.2f, 5.8f)
        lineTo(6.5f, 10.5f)
        arcTo(5.6f, 5.6f, 0f, false, false, 14.5f, 18.5f)
        lineTo(18.2f, 14.8f)
    }

    // Copy: Lucide Copy
    val Copy: ImageVector = outlineIcon("Copy") {
        roundedRect(8f, 8f, 13f, 13f, 2f)
        moveTo(4f, 16f); lineTo(4f, 5f); arcTo(2f, 2f, 0f, false, true, 6f, 3f); lineTo(17f, 3f)
    }

    // Open in New: Lucide ExternalLink
    val OpenInNew: ImageVector = outlineIcon("ExternalLink") {
        moveTo(18f, 13f); lineTo(18f, 19f); arcTo(2f, 2f, 0f, false, true, 16f, 21f); lineTo(5f, 21f); arcTo(2f, 2f, 0f, false, true, 3f, 19f); lineTo(3f, 8f); arcTo(2f, 2f, 0f, false, true, 5f, 6f); lineTo(11f, 6f)
        moveTo(15f, 3f); lineTo(21f, 3f); lineTo(21f, 9f)
        moveTo(10f, 14f); lineTo(21f, 3f)
    }

    // Camera: Lucide Camera
    val Camera: ImageVector = outlineIcon("Camera") {
        roundedRect(2f, 7f, 20f, 14f, 2f)
        circle(12f, 14f, 3.5f)
        moveTo(8f, 7f); lineTo(9.5f, 4.5f); lineTo(14.5f, 4.5f); lineTo(16f, 7f)
    }

    // Photo / Image: Lucide Image
    val PhotoLibrary: ImageVector = outlineIcon("Image") {
        roundedRect(3f, 3f, 18f, 18f, 2f)
        circle(8.5f, 8.5f, 1.5f)
        moveTo(21f, 15f); lineTo(16.5f, 10.5f); lineTo(5f, 21f)
    }

    // PDF / Document File: Lucide FileText
    val Pdf: ImageVector = outlineIcon("FileText") {
        moveTo(4f, 21f); lineTo(4f, 4.5f); arcTo(1.5f, 1.5f, 0f, false, true, 5.5f, 3f); lineTo(14f, 3f); lineTo(20f, 9f); lineTo(20f, 21f); arcTo(1.5f, 1.5f, 0f, false, true, 18.5f, 22.5f); lineTo(5.5f, 22.5f); arcTo(1.5f, 1.5f, 0f, false, true, 4f, 21f); close()
        moveTo(14f, 3f); lineTo(14f, 9f); lineTo(20f, 9f)
        moveTo(8f, 13f); lineTo(16f, 13f)
        moveTo(8f, 17f); lineTo(13f, 17f)
    }
    val DocumentFile: ImageVector get() = Pdf
    val Document: ImageVector get() = Pdf

    // ==========================================
    // 4. Status Badges & Indicators
    // ==========================================

    // Expired / Error: Lucide AlertCircle
    val AlertError: ImageVector = outlineIcon("AlertCircle") {
        circle(12f, 12f, 9.5f)
        moveTo(12f, 7f); lineTo(12f, 13f)
        dot(12f, 16.5f)
    }

    // Expiring Soon: Lucide Clock
    val ExpiryClock: ImageVector = outlineIcon("Clock") {
        circle(12f, 12f, 9.5f)
        moveTo(12f, 7f); lineTo(12f, 12f); lineTo(16f, 14f)
    }
    val Schedule: ImageVector get() = ExpiryClock

    // Active / Success: Lucide CheckCircle
    val SuccessCircle: ImageVector = outlineIcon("CheckCircle") {
        circle(12f, 12f, 9.5f)
        moveTo(8f, 12f); lineTo(11f, 15f); lineTo(16f, 9f)
    }
    val SuccessCheck: ImageVector = outlineIcon("Check") {
        moveTo(4f, 12.5f); lineTo(9.5f, 18f); lineTo(20f, 6.5f)
    }

    // Attention / Warning: Lucide AlertTriangle
    val AlertWarning: ImageVector = outlineIcon("AlertTriangle") {
        moveTo(10.3f, 3.8f); arcTo(2f, 2f, 0f, false, true, 13.7f, 3.8f); lineTo(21.5f, 18.2f); arcTo(2f, 2f, 0f, false, true, 19.8f, 21.2f); lineTo(4.2f, 21.2f); arcTo(2f, 2f, 0f, false, true, 2.5f, 18.2f); close()
        moveTo(12f, 9f); lineTo(12f, 14f)
        dot(12f, 17.5f)
    }
    val Warning: ImageVector get() = AlertWarning

    // Warranty: Lucide ShieldCheck
    val WarrantyBadge: ImageVector = outlineIcon("ShieldCheck") {
        moveTo(12f, 2.5f)
        arcTo(1.5f, 1.5f, 0f, false, true, 13.2f, 3.2f)
        lineTo(19.2f, 5.2f)
        arcTo(1.5f, 1.5f, 0f, false, true, 20.2f, 6.7f)
        lineTo(20.2f, 12.5f)
        arcTo(9f, 9f, 0f, false, true, 12.5f, 21.3f)
        arcTo(1.5f, 1.5f, 0f, false, true, 11.5f, 21.3f)
        arcTo(9f, 9f, 0f, false, true, 3.8f, 12.5f)
        lineTo(3.8f, 6.7f)
        arcTo(1.5f, 1.5f, 0f, false, true, 4.8f, 5.2f)
        lineTo(10.8f, 3.2f)
        arcTo(1.5f, 1.5f, 0f, false, true, 12f, 2.5f)
        close()
        // Embedded checkmark
        moveTo(8.5f, 12.5f); lineTo(11f, 15f); lineTo(15.5f, 10f)
    }
    val Warranty: ImageVector get() = WarrantyBadge
    val ShieldProtection: ImageVector get() = WarrantyBadge

    // Lock / Security
    val SecurityLock: ImageVector = outlineIcon("Lock") {
        roundedRect(4f, 10f, 16f, 11f, 2f)
        moveTo(7f, 10f); lineTo(7f, 6.5f); arcTo(5f, 5f, 0f, false, true, 17f, 6.5f); lineTo(17f, 10f)
        dot(12f, 15.5f)
    }
    val Fingerprint: ImageVector get() = SecurityLock

    // Notification status
    val NotificationsActive: ImageVector get() = Notifications
    val NotificationsDisabled: ImageVector = outlineIcon("BellOff") {
        moveTo(2f, 2f); lineTo(22f, 22f)
        moveTo(8.5f, 8.5f); arcTo(6f, 6f, 0f, false, true, 18f, 8f); lineTo(18f, 14f); lineTo(19.5f, 16.5f)
        moveTo(4f, 17f); lineTo(16.5f, 17f)
        moveTo(10.3f, 20f); arcTo(1.7f, 1.7f, 0f, false, false, 13.7f, 20f)
    }
    val NotificationsOff: ImageVector get() = NotificationsDisabled

    // Calendar alias
    val ExpiryCalendar: ImageVector get() = Dates

    // ==========================================
    // 5. Settings & Preference Controls
    // ==========================================

    // Appearance Theme: Lucide Palette
    val AppearanceTheme: ImageVector = outlineIcon("Palette") {
        circle(12f, 12f, 9.5f)
        dot(8f, 9f)
        dot(12f, 6.5f)
        dot(16f, 9f)
        moveTo(12f, 16f); arcTo(3f, 3f, 0f, false, false, 15f, 13f)
    }

    // Dark Theme: Lucide Moon
    val DarkTheme: ImageVector = outlineIcon("Moon") {
        moveTo(12f, 3f)
        arcTo(9f, 9f, 0f, true, false, 21f, 12f)
        arcTo(7.5f, 7.5f, 0f, false, true, 12f, 3f)
        close()
    }

    // Light Theme: Lucide Sun
    val LightTheme: ImageVector = outlineIcon("Sun") {
        circle(12f, 12f, 4.5f)
        moveTo(12f, 2f); lineTo(12f, 4f)
        moveTo(12f, 20f); lineTo(12f, 22f)
        moveTo(2f, 12f); lineTo(4f, 12f)
        moveTo(20f, 12f); lineTo(22f, 12f)
        moveTo(4.93f, 4.93f); lineTo(6.34f, 6.34f)
        moveTo(17.66f, 17.66f); lineTo(19.07f, 19.07f)
        moveTo(4.93f, 19.07f); lineTo(6.34f, 17.66f)
        moveTo(17.66f, 6.34f); lineTo(19.07f, 4.93f)
    }

    // Language: Lucide Globe
    val Language: ImageVector = outlineIcon("Globe") {
        circle(12f, 12f, 9.5f)
        moveTo(2.5f, 12f); lineTo(21.5f, 12f)
        moveTo(12f, 2.5f)
        arcTo(4.5f, 9.5f, 0f, false, false, 12f, 21.5f)
        arcTo(4.5f, 9.5f, 0f, false, false, 12f, 2.5f)
    }

    // Currency: Lucide CircleDollarSign / Coins
    val Currency: ImageVector = outlineIcon("CircleDollarSign") {
        circle(12f, 12f, 9.5f)
        moveTo(12f, 6.5f); lineTo(12f, 17.5f)
        moveTo(9.5f, 9f); arcTo(2.5f, 2f, 0f, false, true, 14.5f, 9f); lineTo(9.5f, 14.5f); arcTo(2.5f, 2f, 0f, false, false, 14.5f, 15f)
    }

    // Storage Usage: Lucide HardDrive
    val StorageUsage: ImageVector = outlineIcon("HardDrive") {
        roundedRect(2.5f, 4f, 19f, 16f, 2.5f)
        moveTo(2.5f, 14f); lineTo(21.5f, 14f)
        dot(6f, 17.5f)
        dot(9.5f, 17.5f)
    }

    // Backup Export: Dedicated archive crate with ascending upload arrow
    val BackupExport: ImageVector = outlineIcon("BackupExport") {
        moveTo(4f, 14f)
        lineTo(4f, 19f)
        arcTo(2f, 2f, 0f, false, false, 6f, 21f)
        lineTo(18f, 21f)
        arcTo(2f, 2f, 0f, false, false, 20f, 19f)
        lineTo(20f, 14f)
        moveTo(9.5f, 17.5f); lineTo(14.5f, 17.5f)
        moveTo(12f, 13.5f); lineTo(12f, 3.5f)
        moveTo(7.5f, 8f); lineTo(12f, 3.5f); lineTo(16.5f, 8f)
    }

    // Restore Import: Dedicated archive crate with descending import arrow
    val RestoreImport: ImageVector = outlineIcon("RestoreImport") {
        moveTo(4f, 14f)
        lineTo(4f, 19f)
        arcTo(2f, 2f, 0f, false, false, 6f, 21f)
        lineTo(18f, 21f)
        arcTo(2f, 2f, 0f, false, false, 20f, 19f)
        lineTo(20f, 14f)
        moveTo(9.5f, 17.5f); lineTo(14.5f, 17.5f)
        moveTo(12f, 3.5f); lineTo(12f, 13.5f)
        moveTo(7.5f, 9f); lineTo(12f, 13.5f); lineTo(16.5f, 9f)
    }

    // Tune Sliders: Lucide Sliders
    val TuneSliders: ImageVector get() = Settings

    // History Log: Lucide History
    val HistoryLog: ImageVector = outlineIcon("History") {
        moveTo(3.5f, 12f); arcTo(8.5f, 8.5f, 0f, true, true, 6f, 18f)
        moveTo(3.5f, 7f); lineTo(3.5f, 12f); lineTo(8.5f, 12f)
        moveTo(12f, 7f); lineTo(12f, 12f); lineTo(15.5f, 14f)
    }

    // Visibility: Lucide Eye / EyeOff
    val VisibilityOn: ImageVector = outlineIcon("Eye") {
        moveTo(2f, 12f)
        arcTo(11f, 7f, 0f, false, true, 22f, 12f)
        arcTo(11f, 7f, 0f, false, true, 2f, 12f)
        close()
        circle(12f, 12f, 3f)
    }
    val VisibilityOff: ImageVector = outlineIcon("EyeOff") {
        moveTo(2f, 2f); lineTo(22f, 22f)
        moveTo(6.7f, 6.7f); arcTo(11f, 7f, 0f, false, false, 2f, 12f); arcTo(11f, 7f, 0f, false, true, 19.5f, 14.5f)
        circle(12f, 12f, 3f)
    }

    // Location Pin: Lucide MapPin
    val LocationPin: ImageVector = outlineIcon("MapPin") {
        moveTo(12f, 2f)
        arcTo(6f, 6f, 0f, false, true, 18f, 8f)
        arcTo(13f, 13f, 0f, false, true, 12f, 21.5f)
        arcTo(13f, 13f, 0f, false, true, 6f, 8f)
        arcTo(6f, 6f, 0f, false, true, 12f, 2f)
        close()
        circle(12f, 8f, 2f)
    }

    // Category Outline Icons
    val CategoryPantry: ImageVector = outlineIcon("Utensils") {
        moveTo(18f, 2f); lineTo(18f, 22f)
        moveTo(15f, 2f); lineTo(15f, 8f); arcTo(3f, 3f, 0f, false, false, 21f, 8f); lineTo(21f, 2f)
        moveTo(4f, 2f); lineTo(4f, 7f); arcTo(2f, 2f, 0f, false, false, 8f, 7f); lineTo(8f, 2f)
        moveTo(6f, 2f); lineTo(6f, 22f)
    }

    val CategoryHealth: ImageVector = outlineIcon("Activity") {
        moveTo(22f, 12f); lineTo(18f, 12f); lineTo(15f, 21f); lineTo(9f, 3f); lineTo(6f, 12f); lineTo(2f, 12f)
    }

    val CategoryBeauty: ImageVector = outlineIcon("Sparkles") {
        moveTo(12f, 3f); lineTo(14f, 9f); lineTo(20f, 11f); lineTo(14f, 13f); lineTo(12f, 19f); lineTo(10f, 13f); lineTo(4f, 11f); lineTo(10f, 9f); close()
    }

    val CategoryElectronics: ImageVector = outlineIcon("Smartphone") {
        roundedRect(5f, 2f, 14f, 20f, 2.5f)
        dot(12f, 18f)
    }

    val CategoryHome: ImageVector = outlineIcon("Home") {
        moveTo(3f, 9.5f); lineTo(12f, 2.5f); lineTo(21f, 9.5f); lineTo(21f, 20f); arcTo(1.5f, 1.5f, 0f, false, true, 19.5f, 21.5f); lineTo(4.5f, 21.5f); arcTo(1.5f, 1.5f, 0f, false, true, 3f, 20f); close()
        moveTo(9f, 21.5f); lineTo(9f, 13f); lineTo(15f, 13f); lineTo(15f, 21.5f)
    }

    val CategoryTools: ImageVector = outlineIcon("Wrench") {
        moveTo(14.7f, 6.3f); arcTo(4f, 4f, 0f, false, false, 8.4f, 11.6f); lineTo(2.3f, 17.7f); arcTo(2f, 2f, 0f, false, false, 5.1f, 20.5f); lineTo(11.2f, 14.4f); arcTo(4f, 4f, 0f, false, false, 16.5f, 8.1f); lineTo(14.5f, 6.1f); close()
    }

    val CategoryVehicle: ImageVector = outlineIcon("Car") {
        moveTo(5f, 17f); lineTo(19f, 17f)
        moveTo(5f, 17f); lineTo(3.5f, 13f); lineTo(5.5f, 7.5f); arcTo(2f, 2f, 0f, false, true, 7.4f, 6f); lineTo(16.6f, 6f); arcTo(2f, 2f, 0f, false, true, 18.5f, 7.5f); lineTo(20.5f, 13f); lineTo(19f, 17f)
        circle(7.5f, 17f, 2f)
        circle(16.5f, 17f, 2f)
    }

    val CategoryJewelry: ImageVector = outlineIcon("Gem") {
        moveTo(6f, 3f); lineTo(18f, 3f); lineTo(22f, 9f); lineTo(12f, 22f); lineTo(2f, 9f); close()
        moveTo(2f, 9f); lineTo(22f, 9f)
        moveTo(12f, 22f); lineTo(8.5f, 9f); moveTo(12f, 22f); lineTo(15.5f, 9f)
    }

    fun categoryIconFor(category: String): ImageVector {
        val lower = category.lowercase()
        return when {
            "food" in lower || "pantry" in lower || "grocery" in lower -> CategoryPantry
            "medicine" in lower || "health" in lower || "drug" in lower -> CategoryHealth
            "cosmetic" in lower || "skin" in lower || "beauty" in lower -> CategoryBeauty
            "electronic" in lower || "phone" in lower || "laptop" in lower || "computer" in lower -> CategoryElectronics
            "appliance" in lower || "kitchen" in lower -> CategoryPantry
            "furniture" in lower -> CategoryHome
            "audio" in lower || "media" in lower || "tv" in lower -> CategoryElectronics
            "tool" in lower || "hardware" in lower -> CategoryTools
            "system" in lower || "hvac" in lower -> CategoryTools
            "vehicle" in lower || "mobility" in lower || "bike" in lower -> CategoryVehicle
            "jewelry" in lower || "valuable" in lower -> CategoryJewelry
            else -> Items
        }
    }

    // Help: Lucide HelpCircle
    val HelpQuestion: ImageVector = outlineIcon("HelpCircle") {
        circle(12f, 12f, 9.5f)
        moveTo(9.5f, 9f); arcTo(2.5f, 2.5f, 0f, false, true, 14.5f, 9.5f); arcTo(2f, 2f, 0f, false, true, 12f, 13f); lineTo(12f, 14.5f)
        dot(12f, 17.5f)
    }

    // Cloud Outline: Lucide Cloud
    val CloudOutline: ImageVector = outlineIcon("CloudOutline") {
        moveTo(17.5f, 19f)
        lineTo(7f, 19f)
        arcTo(5f, 5f, 0f, false, true, 6.2f, 9.1f)
        arcTo(6f, 6f, 0f, false, true, 17.8f, 10.2f)
        arcTo(4f, 4f, 0f, false, true, 17.5f, 19f)
        close()
    }

    // Refresh: Lucide RefreshCw
    val RefreshSync: ImageVector = outlineIcon("RefreshCw") {
        moveTo(21f, 3f); lineTo(21f, 8f); lineTo(16f, 8f)
        moveTo(20.4f, 15f)
        arcTo(9f, 9f, 0f, true, true, 18.4f, 5.6f)
        lineTo(21f, 8f)
    }

    // Disconnect: Lucide Unlink2 (broken chain halves, zero arrows)
    val Disconnect: ImageVector = outlineIcon("Unlink2") {
        moveTo(9f, 17f)
        lineTo(7f, 17f)
        arcTo(5f, 5f, 0f, false, true, 7f, 7f)
        lineTo(9f, 7f)
        moveTo(15f, 7f)
        lineTo(17f, 7f)
        arcTo(5f, 5f, 0f, false, true, 17f, 17f)
        lineTo(15f, 17f)
        moveTo(12f, 2f)
        lineTo(12f, 5f)
        moveTo(12f, 19f)
        lineTo(12f, 22f)
    }
}

/**
 * Standard icon sizing rules across Keepwise.
 */
object KeepwiseIconSizes {
    val BottomNav: Dp = 24.dp
    val MoreRowLeading: Dp = 24.dp
    val InlineAction: Dp = 20.dp
    val SmallStatus: Dp = 16.dp
    val HeroBadge: Dp = 28.dp

    // Aliases
    val Leading: Dp get() = MoreRowLeading
    val Inline: Dp get() = InlineAction
    val Small: Dp get() = SmallStatus
}
