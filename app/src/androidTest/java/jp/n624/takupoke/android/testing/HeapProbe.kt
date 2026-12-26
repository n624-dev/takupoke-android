package jp.n624.takupoke.android.testing

import android.util.Log
import org.junit.runner.Description
import org.junit.runner.notification.RunListener

class HeapProbe : RunListener() {
    private fun used() = Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) / 1024 }
    override fun testFinished(description: Description) {
        val before = used()
        Runtime.getRuntime().gc()
        System.runFinalization()
        Runtime.getRuntime().gc()
        Log.i("HeapProbe", "before=${before}K after=${used()}K max=${Runtime.getRuntime().maxMemory() / 1024}K native=${android.os.Debug.getNativeHeapAllocatedSize() / 1024}K ${description.methodName}")
    }
}
