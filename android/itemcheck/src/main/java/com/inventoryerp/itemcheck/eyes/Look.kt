package com.inventoryerp.itemcheck.eyes

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.inventoryerp.itemcheck.core.Model
import com.inventoryerp.itemcheck.core.Picture
import com.inventoryerp.itemcheck.core.Square
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.sqrt

/** Turns a picture into a row of numbers: two photos of the same item give rows that point in nearly the same direction. */
class Look(model: ByteArray, private val kind: Model, threads: Int) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val session = env.createSession(model, OrtSession.SessionOptions().apply { setIntraOpNumThreads(threads) })

    fun of(picture: Picture, cut: Square): FloatArray = of(picture.input(cut, SIZE, MEAN, SPREAD))

    fun of(input: FloatArray): FloatArray =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use { t ->
            session.run(mapOf("pixel_values" to t), setOf(kind.output)).use { r ->
                val out = r[0] as OnnxTensor
                val all = out.floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }
                when (kind) {
                    Model.MOBILE -> unit(all)
                    // One row for the whole picture, then one for each of its 256 patches: the first, and the average of the rest
                    Model.DINO -> {
                        val n = out.info.shape[2].toInt()
                        val whole = FloatArray(n) { all[it] }
                        val patches = FloatArray(n)
                        for (i in n until all.size) patches[i % n] += all[i]
                        unit(unit(whole) + unit(patches))
                    }
                }
            }
        }

    override fun close() = session.close()

    companion object {
        const val SIZE = 224
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val SPREAD = floatArrayOf(0.229f, 0.224f, 0.225f)

        fun unit(v: FloatArray): FloatArray {
            var sum = 0f
            for (x in v) sum += x * x
            val length = sqrt(sum)
            return if (length == 0f) v else FloatArray(v.size) { v[it] / length }
        }
    }
}
