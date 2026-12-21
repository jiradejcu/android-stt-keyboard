package com.voicekb.ui

import android.app.Activity
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/** Tiny helpers so the screens can be built in code without XML/AndroidX. */
fun Activity.dp(v: Int) =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun LinearLayout.heading(text: String) = TextView(context).apply {
    this.text = text; textSize = 20f; setTypeface(typeface, Typeface.BOLD)
    setPadding(0, (24 * resources.displayMetrics.density).toInt(), 0, 8)
}.also { addView(it) }

fun LinearLayout.label(text: String = "", size: Float = 15f) = TextView(context).apply {
    this.text = text; textSize = size; setPadding(0, 6, 0, 6)
}.also { addView(it) }

fun LinearLayout.button(text: String, onClick: () -> Unit) = Button(context).apply {
    this.text = text; isAllCaps = false; setOnClickListener { onClick() }
}.also { addView(it) }

fun LinearLayout.switch(text: String, initial: Boolean, onChange: (Boolean) -> Unit) = Switch(context).apply {
    this.text = text; textSize = 15f; isChecked = initial
    setPadding(0, 12, 0, 12)
    setOnCheckedChangeListener { _, v -> onChange(v) }
}.also { addView(it) }

/** Buttons side by side, sharing the width. */
fun LinearLayout.row(vararg buttons: Pair<String, () -> Unit>) = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    buttons.forEach { (t, f) ->
        addView(Button(context).apply { text = t; isAllCaps = false; setOnClickListener { f() } },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }
}.also { addView(it) }

fun LinearLayout.add(v: View) = v.also { addView(it) }
