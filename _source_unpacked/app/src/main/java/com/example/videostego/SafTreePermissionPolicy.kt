package com.example.videostego

/** Pure bit/receipt rules for the read+write grant required by background SAF publication. */
internal object SafTreePermissionPolicy {
    fun hasReadWrite(hasRead: Boolean, hasWrite: Boolean): Boolean = hasRead && hasWrite

    fun requiredFlags(readFlag: Int, writeFlag: Int): Int = readFlag or writeFlag

    fun pickerGrantIsComplete(grantedFlags: Int, readFlag: Int, writeFlag: Int): Boolean {
        val required = requiredFlags(readFlag, writeFlag)
        return grantedFlags and required == required
    }
}
