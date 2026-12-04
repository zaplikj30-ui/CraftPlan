package cz.craftplan.app

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Owns the observable user preferences for one editor ViewModel. */
internal class EditorPreferences {
    var preferences: SharedPreferences? = null
        private set

    var organizationViewMode by mutableStateOf(OrganizationViewMode.NAMES)
        private set
    var photoCamera by mutableStateOf<PhotoCamera?>(null)
        private set
    var photoQualityPreferences by mutableStateOf(PhotoQualityPreferences())
        private set
    var toolbarExpanded by mutableStateOf(false)
        private set
    var toolbarExtraExpanded by mutableStateOf(false)
        private set
    var toolbarLayout by mutableStateOf(ToolbarLayout.Default)
        private set
    var dimensionsRequireSelection by mutableStateOf(false)
        private set
    var cameraPreviewEnabled by mutableStateOf(true)
        private set
    var toolbarHintsEnabled by mutableStateOf(true)
        private set
    var labelsLocked by mutableStateOf(false)
        private set
    var statusBarSettings by mutableStateOf(EditorStatusBarSettings())
        private set
    var dimensionAppearance by mutableStateOf(DimensionAppearance())
        private set

    fun restore(source: SharedPreferences, restoreDiagnostics: () -> Unit) {
        if (preferences != null) return
        preferences = source
        organizationViewMode = OrganizationViewMode.fromPreference(source.all["organization_view_mode"] as? String)
        photoCamera = PhotoCamera.fromPreference(source.all["photo_camera"] as? String)
        photoQualityPreferences = PhotoQualityPreferences.fromPreferences(
            source.all["photo_camera_quality"] as? String, source.all["photo_import_quality"] as? String,
        )
        // The coordinator restores its diagnostic flags before the UI preferences.
        restoreDiagnostics()
        toolbarExpanded = source.getBoolean("toolbar_expanded", false)
        toolbarExtraExpanded = source.getBoolean("toolbar_extra_expanded", false)
        dimensionsRequireSelection = source.getBoolean("dimensions_require_selection", false)
        toolbarLayout = ToolbarLayout.fromPreference(source.all["toolbar_icon_layout"] as? String)
        cameraPreviewEnabled = source.getBoolean("camera_preview_enabled", true)
        toolbarHintsEnabled = source.getBoolean("toolbar_hints_enabled", true)
        labelsLocked = source.getBoolean("labels_locked", false)
        val legacyAppearance = source.getInt("dimension_appearance_calibration", 0) < 1
        val geometryPercent = source.getInt("dimension_geometry_size", 100)
        val labelPercent = source.getInt("dimension_label_size", 100)
        val tolerance = source.getInt("dimension_inline_drag_tolerance_degrees", DEFAULT_INLINE_DRAG_TOLERANCE_DEGREES)
        dimensionAppearance = DimensionAppearance(
            inline = source.getBoolean("dimension_label_inline", true),
            background = if (legacyAppearance) DimensionLabelBackground.TRANSPARENT else
                DimensionLabelBackground.fromPreference(source.getString("dimension_label_background", null),
                    source.getBoolean("dimension_label_transparent", true)),
            geometryPercent = if (legacyAppearance) rebaseLegacyDimensionSize(geometryPercent, DIMENSION_GEOMETRY_BASE_PERCENT)
                else dimensionSizePercent(geometryPercent),
            labelPercent = if (legacyAppearance) rebaseLegacyDimensionSize(labelPercent, DIMENSION_LABEL_BASE_PERCENT)
                else dimensionSizePercent(labelPercent),
            inlineDragToleranceDegrees = if (legacyAppearance && tolerance == 20) DEFAULT_INLINE_DRAG_TOLERANCE_DEGREES
                else clampInlineDragTolerance(tolerance),
            geometryColor = DimensionColor.fromPreference(source.getString("dimension_geometry_color", null), DimensionColor.YELLOW),
            labelColor = DimensionColor.fromPreference(source.getString("dimension_label_color", null), DimensionColor.WHITE),
        )
        if (legacyAppearance) {
            // Old transparency was false by default and was written even when only a size changed.
            // Adopt the new reference default once; subsequent choices are retained unchanged.
            source.edit().putString("dimension_label_background", dimensionAppearance.background.name)
                .putInt("dimension_geometry_size", dimensionAppearance.geometryPercent)
                .putInt("dimension_label_size", dimensionAppearance.labelPercent)
                .putInt("dimension_inline_drag_tolerance_degrees", dimensionAppearance.inlineDragToleranceDegrees)
                .putInt("dimension_appearance_calibration", 1).apply()
        }
        statusBarSettings = EditorStatusBarSettings(
            portraitOverride = if (source.contains("status_bar_hide_portrait")) source.getBoolean("status_bar_hide_portrait", false) else null,
            landscapeOverride = if (source.contains("status_bar_hide_landscape")) source.getBoolean("status_bar_hide_landscape", false) else null,
        )
    }

    fun chooseOrganizationViewMode(mode: OrganizationViewMode) {
        organizationViewMode = mode
        preferences?.edit()?.putString("organization_view_mode", mode.preference)?.apply()
    }

    fun choosePhotoCamera(camera: PhotoCamera) {
        photoCamera = camera
        preferences?.edit()?.putString("photo_camera", camera.preferenceValue)?.apply()
    }

    fun setDefaultPhotoQuality(forCamera: Boolean, quality: PhotoQuality) {
        photoQualityPreferences = photoQualityPreferences.update(forCamera, quality)
        val key = if (forCamera) "photo_camera_quality" else "photo_import_quality"
        preferences?.edit()?.putString(key, quality.storedName)?.apply()
    }

    fun moveToolbarIcon(icon: ToolbarIcon, drop: ToolbarDrop) {
        updateToolbarLayout(toolbarLayout.move(icon, drop))
    }

    fun resetToolbarLayout() {
        updateToolbarLayout(ToolbarLayout.Default)
    }

    fun updateCameraPreviewEnabled(enabled: Boolean) {
        cameraPreviewEnabled = enabled
        preferences?.edit()?.putBoolean("camera_preview_enabled", enabled)?.apply()
    }

    fun updateDimensionsRequireSelection(enabled: Boolean) {
        dimensionsRequireSelection = enabled
        preferences?.edit()?.putBoolean("dimensions_require_selection", enabled)?.apply()
    }

    fun updateDimensionAppearance(value: DimensionAppearance) {
        if (dimensionAppearance == value) return
        dimensionAppearance = value
        preferences?.edit()
            ?.putBoolean("dimension_label_inline", value.inline)
            ?.putString("dimension_label_background", value.background.name)
            ?.putString("dimension_geometry_color", value.geometryColor.name)
            ?.putString("dimension_label_color", value.labelColor.name)
            ?.putInt("dimension_geometry_size", value.geometryPercent)
            ?.putInt("dimension_label_size", value.labelPercent)
            ?.putInt("dimension_inline_drag_tolerance_degrees", value.inlineDragToleranceDegrees)
            ?.apply()
    }

    fun setStatusBarHidden(portrait: Boolean, hidden: Boolean) {
        statusBarSettings = statusBarSettings.withHidden(portrait, hidden)
        preferences?.edit()?.putBoolean(
            if (portrait) "status_bar_hide_portrait" else "status_bar_hide_landscape", hidden,
        )?.apply()
    }

    private fun updateToolbarLayout(layout: ToolbarLayout) {
        if (layout == toolbarLayout) return
        toolbarLayout = layout
        preferences?.edit()?.putString("toolbar_icon_layout", layout.toPreference())?.apply()
    }

    fun updateToolbarHintsEnabled(enabled: Boolean) {
        toolbarHintsEnabled = enabled
        preferences?.edit()?.putBoolean("toolbar_hints_enabled", enabled)?.apply()
    }

    fun setToolbarExpansion(expanded: Boolean, extraExpanded: Boolean, onChanged: () -> Unit) {
        if (toolbarExpanded == expanded && toolbarExtraExpanded == extraExpanded) return
        toolbarExpanded = expanded
        toolbarExtraExpanded = extraExpanded
        onChanged()
        preferences?.edit()
            ?.putBoolean("toolbar_expanded", expanded)
            ?.putBoolean("toolbar_extra_expanded", extraExpanded)
            ?.apply()
    }

    fun setToolbarExtraExpansion(expanded: Boolean, onChanged: () -> Unit) {
        if (toolbarExtraExpanded == expanded) return
        toolbarExtraExpanded = expanded
        onChanged()
        preferences?.edit()?.putBoolean("toolbar_extra_expanded", expanded)?.apply()
    }

    fun toggleLabelLock(onChanged: () -> Unit) {
        labelsLocked = !labelsLocked
        onChanged()
        preferences?.edit()?.putBoolean("labels_locked", labelsLocked)?.apply()
    }
}
