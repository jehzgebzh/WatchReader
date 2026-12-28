package com.watchreader.ui.components

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import com.watchreader.ui.theme.LocalWatchContentColor

/**
 * Ultra-lightweight pure-Foundation Text wrapper compatible with Android 7.0+ (API 24+).
 * Replaces `androidx.wear.compose.material.Text` (which requires API 25+) while reducing
 * composition depth and memory allocations on legacy smartwatches.
 */
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    style: TextStyle = TextStyle.Default
) {
    val resolvedColor = when {
        color != Color.Unspecified -> color
        style.color != Color.Unspecified -> style.color
        else -> LocalWatchContentColor.current
    }
    // Zero-allocation fast path when caller passes a pre-built TextStyle (e.g., ReaderScreen pages/paragraphs)
    val noOverrides = color == Color.Unspecified &&
        fontSize == TextUnit.Unspecified &&
        fontStyle == null &&
        fontWeight == null &&
        fontFamily == null &&
        letterSpacing == TextUnit.Unspecified &&
        textDecoration == null &&
        textAlign == null &&
        lineHeight == TextUnit.Unspecified
    val mergedStyle = if (noOverrides && style.color != Color.Unspecified) {
        style
    } else if (style === TextStyle.Default) {
        remember(
            resolvedColor,
            fontSize,
            fontStyle,
            fontWeight,
            fontFamily,
            letterSpacing,
            textDecoration,
            textAlign,
            lineHeight
        ) {
            TextStyle(
                color = resolvedColor,
                fontSize = fontSize,
                fontWeight = fontWeight,
                fontStyle = fontStyle,
                fontFamily = fontFamily,
                letterSpacing = letterSpacing,
                textDecoration = textDecoration,
                textAlign = textAlign ?: TextAlign.Unspecified,
                lineHeight = lineHeight
            )
        }
    } else {
        remember(
            style,
            resolvedColor,
            fontSize,
            fontStyle,
            fontWeight,
            fontFamily,
            letterSpacing,
            textDecoration,
            textAlign,
            lineHeight
        ) {
            style.merge(
                TextStyle(
                    color = resolvedColor,
                    fontSize = fontSize,
                    fontWeight = fontWeight,
                    fontStyle = fontStyle,
                    fontFamily = fontFamily,
                    letterSpacing = letterSpacing,
                    textDecoration = textDecoration,
                    textAlign = textAlign ?: TextAlign.Unspecified,
                    lineHeight = lineHeight
                )
            )
        }
    }
    BasicText(
        text = text,
        modifier = modifier,
        style = mergedStyle,
        overflow = overflow,
        softWrap = softWrap,
        maxLines = maxLines,
        minLines = minLines
    )
}

@Composable
fun Text(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    style: TextStyle = TextStyle.Default
) {
    val resolvedColor = when {
        color != Color.Unspecified -> color
        style.color != Color.Unspecified -> style.color
        else -> LocalWatchContentColor.current
    }
    // Zero-allocation fast path when caller passes a pre-built TextStyle (e.g., ReaderScreen pages/paragraphs)
    val noOverrides = color == Color.Unspecified &&
        fontSize == TextUnit.Unspecified &&
        fontStyle == null &&
        fontWeight == null &&
        fontFamily == null &&
        letterSpacing == TextUnit.Unspecified &&
        textDecoration == null &&
        textAlign == null &&
        lineHeight == TextUnit.Unspecified
    val mergedStyle = if (noOverrides && style.color != Color.Unspecified) {
        style
    } else if (style === TextStyle.Default) {
        remember(
            resolvedColor,
            fontSize,
            fontStyle,
            fontWeight,
            fontFamily,
            letterSpacing,
            textDecoration,
            textAlign,
            lineHeight
        ) {
            TextStyle(
                color = resolvedColor,
                fontSize = fontSize,
                fontWeight = fontWeight,
                fontStyle = fontStyle,
                fontFamily = fontFamily,
                letterSpacing = letterSpacing,
                textDecoration = textDecoration,
                textAlign = textAlign ?: TextAlign.Unspecified,
                lineHeight = lineHeight
            )
        }
    } else {
        remember(
            style,
            resolvedColor,
            fontSize,
            fontStyle,
            fontWeight,
            fontFamily,
            letterSpacing,
            textDecoration,
            textAlign,
            lineHeight
        ) {
            style.merge(
                TextStyle(
                    color = resolvedColor,
                    fontSize = fontSize,
                    fontWeight = fontWeight,
                    fontStyle = fontStyle,
                    fontFamily = fontFamily,
                    letterSpacing = letterSpacing,
                    textDecoration = textDecoration,
                    textAlign = textAlign ?: TextAlign.Unspecified,
                    lineHeight = lineHeight
                )
            )
        }
    }
    BasicText(
        text = text,
        modifier = modifier,
        style = mergedStyle,
        overflow = overflow,
        softWrap = softWrap,
        maxLines = maxLines,
        minLines = minLines
    )
}
