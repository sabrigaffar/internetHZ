package com.spectral.browser

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class ComplexFft256 {
    private val n = 256
    private val bits = 8
    private val bitRev = IntArray(n)
    private val cosTable = DoubleArray(n / 2)
    private val sinTable = DoubleArray(n / 2)

    init {
        for (i in 0 until n) {
            var r = 0
            var x = i
            for (b in 0 until bits) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = r
        }
        for (i in 0 until n / 2) {
            val angle = -2.0 * PI * i / n.toDouble()
            cosTable[i] = cos(angle)
            sinTable[i] = sin(angle)
        }
    }

    fun fftInPlace(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var size = 2
        while (size <= n) {
            val half = size ushr 1
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in i until i + half) {
                    val c = cosTable[k]
                    val s = sinTable[k]
                    val tRe = re[j + half] * c - im[j + half] * s
                    val tIm = re[j + half] * s + im[j + half] * c
                    re[j + half] = re[j] - tRe
                    im[j + half] = im[j] - tIm
                    re[j] += tRe
                    im[j] += tIm
                    k += step
                }
                i += size
            }
            size = size shl 1
        }
    }

    fun ifftInPlace(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until n) im[i] = -im[i]
        fftInPlace(re, im)
        val invN = 1.0 / n.toDouble()
        for (i in 0 until n) {
            re[i] *= invN
            im[i] = -im[i] * invN
        }
    }
}
