package dev.motonav.bridge
import java.nio.ByteBuffer
object VisualPixelReader {
    fun rect(width:Int,height:Int)=VisualRect(kotlin.math.round(.045*width).toInt(),kotlin.math.round(.048*height).toInt(),
        kotlin.math.round(.19*width).toInt(),kotlin.math.round(.12*height).toInt())
    fun read(width:Int,height:Int,pixelStride:Int,rowStride:Int,buffer:ByteBuffer):VisualRoi {
        require(width>0 && height>0 && pixelStride>=4 && rowStride.toLong()>=width.toLong()*pixelStride)
        val r=rect(width,height);require(r.width>0 && r.height>0 && r.width.toLong()*r.height<=1_000_000)
        val base=buffer.position().toLong();val last=base+(r.bottom-1L)*rowStride+(r.right-1L)*pixelStride+2
        require(last<buffer.limit()) {"ROI outside plane"}
        val out=IntArray(r.width*r.height)
        for(y in 0 until r.height)for(x in 0 until r.width) {
            val n=(base+(r.top+y).toLong()*rowStride+(r.left+x).toLong()*pixelStride).toInt()
            out[y*r.width+x]=((buffer.get(n).toInt() and 255) shl 16) or
                ((buffer.get(n+1).toInt() and 255) shl 8) or (buffer.get(n+2).toInt() and 255)
        }
        return VisualRoi(r,out)
    }
    /**
     * Same pixels as [read], for an arbitrary [roi], but copied a row at a time
     * instead of three `get()` calls per pixel: the guidance core is 1037x854,
     * which as per-byte reads is ~2.6M calls per frame and 20-50 ms of jitter.
     * The [scratch] buffer is reused by the caller to keep the frame loop
     * allocation-free.
     */
    fun readRoi(width:Int,height:Int,pixelStride:Int,rowStride:Int,buffer:ByteBuffer,
                roi:VisualRect,scratch:ByteArray?=null):VisualRoi {
        require(width>0 && height>0 && pixelStride>=4 && rowStride.toLong()>=width.toLong()*pixelStride)
        require(roi.width>0 && roi.height>0 && roi.left>=0 && roi.top>=0 && roi.right<=width && roi.bottom<=height) {
            "ROI $roi outside ${width}x$height"
        }
        require(roi.width.toLong()*roi.height<=1_000_000) {"ROI too large: $roi"}
        val rowBytes=roi.width*pixelStride
        val row=if(scratch!=null&&scratch.size>=rowBytes)scratch else ByteArray(rowBytes)
        val out=IntArray(roi.width*roi.height)
        val base=buffer.position().toLong()
        val view=buffer.duplicate()
        for(y in 0 until roi.height) {
            val start=base+(roi.top+y).toLong()*rowStride+roi.left.toLong()*pixelStride
            require(start+rowBytes<=buffer.limit()) {"ROI outside plane"}
            view.position(start.toInt())
            view.get(row,0,rowBytes)
            val outBase=y*roi.width
            for(x in 0 until roi.width) {
                val n=x*pixelStride
                out[outBase+x]=((row[n].toInt() and 255) shl 16) or
                    ((row[n+1].toInt() and 255) shl 8) or (row[n+2].toInt() and 255)
            }
        }
        return VisualRoi(roi,out)
    }
}
