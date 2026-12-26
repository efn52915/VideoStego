package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Test

class FileTaskLabelsTest {
    @Test fun zipWorkersHaveReadableNames() {
        assertEquals("ZIP 压缩/解压", FileTaskLabels.displayName("fm-zip-worker"))
        assertEquals("ZIP 完整性测试", FileTaskLabels.displayName("fm-zip-integrity"))
        assertEquals("编辑 ZIP 条目", FileTaskLabels.displayName("fm-zip-edit"))
    }

    @Test fun archiveWorkersAreClassifiedBeforeGenericNames() {
        assertEquals("已停用的 RAR 创建任务", FileTaskLabels.displayName("fm-rar5-create"))
        assertEquals("创建 7Z 压缩包", FileTaskLabels.displayName("fm-7z-create"))
        assertEquals("TAR 完整性测试", FileTaskLabels.displayName("fm-tar-integrity"))
    }

    @Test fun normalFileOperationsHaveReadableNames() {
        assertEquals("复制文件", FileTaskLabels.displayName("fm-copy"))
        assertEquals("删除文件", FileTaskLabels.displayName("fm-delete"))
        assertEquals("隐藏/取消隐藏文件", FileTaskLabels.displayName("fm-hide"))
    }
}
