package com.example.videostego

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.view.Gravity
import android.view.ViewGroup

    internal fun MainActivity.createCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2px(20f), dp2px(20f), dp2px(20f), dp2px(20f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(colorCard))
                cornerRadius = dp2px(20f).toFloat()
                setStroke(dp2px(1f), Color.parseColor(colorInputStroke))
            }
            elevation = dp2px(3f).toFloat()
        }
    }

    internal fun MainActivity.createLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 18f
            setTextColor(Color.parseColor(colorTextMain))
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp2px(12f))
        }
    }

    internal fun MainActivity.createButton(text: String, colorHex: String): TextView {
        val buttonColor = Color.parseColor(colorHex)
        val buttonTextColor = com.example.videostego.ui.fm.ZArchiverTheme.ensureReadableOn(Color.WHITE, buttonColor)
        return TextView(this).apply {
            this.text = text
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(buttonTextColor)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { setColor(buttonColor); cornerRadius = dp2px(14f).toFloat() }
            setPadding(dp2px(12f), dp2px(14f), dp2px(12f), dp2px(14f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp2px(10f) }
        }
    }

    internal fun MainActivity.createTextView(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.parseColor(colorTextSub))
            setPadding(dp2px(4f), dp2px(6f), 0, dp2px(6f))
        }
    }

    internal fun MainActivity.createEditText(hintStr: String): EditText {
        return EditText(this).apply {
            hint = hintStr
            textSize = 16f
            setTextColor(Color.parseColor(colorTextMain))
            setHintTextColor(Color.parseColor(colorTextSub))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = GradientDrawable().apply { setColor(Color.parseColor(colorInputBg)); cornerRadius = dp2px(10f).toFloat(); setStroke(dp2px(1f), Color.parseColor(colorInputStroke)) }
            setPadding(dp2px(16f), dp2px(12f), dp2px(16f), dp2px(12f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp2px(10f) }
        }
    }

    /**
     * 在密码输入框右侧添加独立的查看/隐藏按钮。
     * 不改变 EditText 的文本内容，因此不会影响加密或解密密码。
     */
    internal fun MainActivity.addPasswordField(parent: LinearLayout, editText: EditText) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp2px(10f)
            }
        }

        editText.layoutParams = LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f
        ).apply {
            topMargin = 0
        }

        val eyeButton = TextView(this).apply {
            text = "查看"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(colorPrimary))
            setPadding(
                dp2px(12f),
                dp2px(12f),
                dp2px(8f),
                dp2px(12f)
            )
            isClickable = true
            isFocusable = true
        }

        var passwordVisible = false

        eyeButton.setOnClickListener {
            val cursor = editText.selectionStart.coerceAtLeast(0)
            passwordVisible = !passwordVisible

            editText.transformationMethod =
                if (passwordVisible) {
                    android.text.method.HideReturnsTransformationMethod.getInstance()
                } else {
                    android.text.method.PasswordTransformationMethod.getInstance()
                }

            eyeButton.text = if (passwordVisible) "隐藏" else "查看"

            val position = cursor.coerceAtMost(editText.text.length)
            editText.setSelection(position)
        }

        row.addView(editText)
        row.addView(
            eyeButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        parent.addView(row)
    }

