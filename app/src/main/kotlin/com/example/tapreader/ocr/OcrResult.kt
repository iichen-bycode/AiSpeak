package com.example.tapreader.ocr

import android.graphics.Rect

/** Tesseract text lines with their positions in the cropped ROI bitmap. */
data class OcrTextLine(
    val text: String,
    val bounds: Rect,
    val paragraphIndex: Int,
)

data class OcrResult(
    val text: String,
    val lines: List<OcrTextLine>,
    val imageWidth: Int,
    val imageHeight: Int,
)
