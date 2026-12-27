package com.example.videostego

import android.graphics.drawable.GradientDrawable
import androidx.work.Data
import androidx.work.WorkInfo

/** Small shared UI/data adapters kept outside the large Activity coordinator. */
internal fun FileManagerActivity.dp(value: Int): Int =
    (value * resources.displayMetrics.density + .5f).toInt()

internal fun FileManagerActivity.sp(value: Float): Float =
    value * resources.displayMetrics.scaledDensity

internal fun FileManagerActivity.color(hex: Long): Int = hex.toInt()

internal fun FileManagerActivity.panel(fillColor: Int, radius: Int = 10): GradientDrawable =
    GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dp(radius).toFloat()
    }

internal fun FileManagerActivity.persistentTaskData(info: WorkInfo): Data =
    runCatching { PersistentTaskMetadataStore.get(applicationContext, info.id) }
        .getOrElse { error ->
            DiagnosticCenter.record(
                applicationContext, "任务中心", "任务输入元数据不可读取",
                "taskId=${info.id}; error=${error.message ?: error.javaClass.simpleName}", error, "ERROR"
            )
            Data.EMPTY
        }
