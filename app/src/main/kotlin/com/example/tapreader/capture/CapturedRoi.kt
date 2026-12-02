package com.example.tapreader.capture

import android.graphics.Bitmap

/** A cropped frame plus the point within it used to select the nearest OCR line. */
data class CapturedRoi(
    val bitmap: Bitmap,
    val focusX: Int,
    val focusY: Int,
)
