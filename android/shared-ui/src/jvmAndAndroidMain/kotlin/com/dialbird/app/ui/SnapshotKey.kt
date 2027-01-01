package com.dialbird.app.ui

// Structural equality of immutable provider lists can scan the entire catalog on the UI thread.
internal class SnapshotKey(private val value: Any?) {
    override fun equals(other: Any?) = other is SnapshotKey && value === other.value
    override fun hashCode() = System.identityHashCode(value)
}
