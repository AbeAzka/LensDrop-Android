package com.indodevstudio.lensdrop.models

import kotlin.math.abs

data class PhotoEditSettings(
    var rotationDegrees: Int = 0,
    var flipHorizontal: Boolean = false,
    var brightness: Float = 0f,     // -0.40f .. +0.40f
    var contrast: Float = 1.0f,     // 0.60f .. 1.60f
    var saturation: Float = 1.0f,   // 0.0f .. 1.80f
    var jpegQuality: Int = 95,
    var presetName: String = "Original"
) {
    val hasEdits: Boolean
        get() = rotationDegrees != 0 ||
                flipHorizontal ||
                abs(brightness) > 0.001f ||
                abs(contrast - 1.0f) > 0.001f ||
                abs(saturation - 1.0f) > 0.001f
}

