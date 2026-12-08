package dev.motonav.bridge
import kotlin.math.*
data class VisualTemplateScore(val semantic:String,val score:Double,val templateId:String)
data class VisualClassification(val turn:VisualTurn,val reason:String,val top1:VisualTemplateScore?=null,
    val top2:VisualTemplateScore?=null,val experimentalStraight:VisualTemplateScore?=null,val packedMask:ByteArray?=null,
    val whiteRatio:Double?=null,val grayCoreRatio:Double?=null) {
    val margin get()=if(top1!=null && top2!=null)top1.score-top2.score else null
}
class VisualManeuverExtractor(private val templates:VisualBaselineTemplates) {
    fun classify(rgb:IntArray,width:Int,height:Int):VisualClassification {
        if(width<=0 || height<=0 || width.toLong()*height!=rgb.size.toLong() || rgb.size>1_000_000)
            return VisualClassification(VisualTurn.UNKNOWN,"INVALID_ROI")
        val white=BooleanArray(rgb.size);val gray=BooleanArray(rgb.size);var count=0
        for(i in rgb.indices) {
            val r=(rgb[i] ushr 16) and 255;val g=(rgb[i] ushr 8) and 255;val b=rgb[i] and 255
            val low=minOf(r,g,b);val high=maxOf(r,g,b)
            white[i]=low>=210 && high-low<=50;if(white[i])count++
            gray[i]=low>=75 && high<=200 && high-low<=35
        }
        var grayCount=0
        for(y in 1 until height-1)for(x in 1 until width-1) {
            var all=true
            for(dy in -1..1)for(dx in -1..1)if(!gray[(y+dy)*width+x+dx])all=false
            if(all)grayCount++
        }
        val ratio=count.toDouble()/rgb.size;val grayRatio=grayCount.toDouble()/rgb.size
        fun reject(reason:String)=VisualClassification(VisualTurn.UNKNOWN,reason,whiteRatio=ratio,grayCoreRatio=grayRatio)
        if(ratio<.025)return reject("ROI_EMPTY_OR_TOO_SMALL")
        if(ratio>.55)return reject("ROI_DENSE_BACKGROUND")
        val visited=BooleanArray(rgb.size);val components=mutableListOf<IntArray>()
        val queue=IntArray(rgb.size)
        for(start in white.indices) {
            if(!white[start] || visited[start])continue
            var read=0;var write=1;var edge=false;queue[0]=start;visited[start]=true
            while(read<write) {
                val n=queue[read++];val x=n%width;val y=n/width
                if(x==0 || x==width-1 || y==0 || y==height-1)edge=true
                fun visit(v:Int) {if(!visited[v] && white[v]) {visited[v]=true;queue[write++]=v}}
                if(x>0)visit(n-1);if(x<width-1)visit(n+1);if(y>0)visit(n-width);if(y<height-1)visit(n+width)
            }
            if(!edge && write>=10)components.add(queue.copyOf(write))
        }
        components.sortByDescending {it.size}
        if(components.isEmpty())return reject("ROI_CLIPPED_OR_TEXT_INTRUSION")
        val main=components.first();val left=main.minOf {it%width};val right=main.maxOf {it%width};val bottom=main.maxOf {it/width}
        val clean=BooleanArray(rgb.size)
        components.forEachIndexed {i,cc->
            val included=i==0 || (cc.minOf {it%width}>=left && cc.maxOf {it%width}<=right &&
                cc.minOf {it/width}>bottom && cc.minOf {it/width}-bottom<=40)
            if(included)cc.forEach {clean[it]=true}
        }
        val indices=clean.indices.filter {clean[it]};val x0=indices.minOf {it%width};val y0=indices.minOf {it/width}
        val sw=indices.maxOf {it%width}-x0+1;val sh=indices.maxOf {it/width}-y0+1
        var dw=sw;var dh=sh
        if(sw>56 || sh>56) {
            val aspect=sw.toDouble()/sh
            // Pillow thumbnail保比例舍入：相同误差取floor，不额外重采样。
            fun nearest(v:Double,error:(Int)->Double):Int {
                val a=floor(v).toInt();val b=ceil(v).toInt();return maxOf(1,if(error(a)<=error(b))a else b)
            }
            if(aspect<=1) {dh=56;dw=nearest(dh*aspect) {abs(aspect-it.toDouble()/dh)}}
            else {dw=56;dh=nearest(dw/aspect) {if(it==0)0.0 else abs(aspect-dw.toDouble()/it)}}
        }
        val mask=BooleanArray(4096);val ox=(64-dw)/2;val oy=(64-dh)/2
        for(y in 0 until dh)for(x in 0 until dw) {
            val sx=minOf(sw-1,((x+.5)*sw/dw).toInt());val sy=minOf(sh-1,((y+.5)*sh/dh).toInt())
            mask[(oy+y)*64+ox+x]=clean[(y0+sy)*width+x0+sx]
        }
        val packed=ByteArray(512)
        mask.forEachIndexed {i,v->if(v)packed[i/8]=(packed[i/8].toInt() or (1 shl (7-i%8))).toByte()}
        fun score(t:VisualTemplate):VisualTemplateScore {
            var intersection=0;var union=0
            for(i in mask.indices) {if(mask[i] && t.mask[i])intersection++;if(mask[i] || t.mask[i])union++}
            return VisualTemplateScore(t.semantic,intersection.toDouble()/maxOf(1,union),t.id)
        }
        val ranked=templates.primary.map {score(it)}.sortedByDescending {it.score};val first=ranked[0];val second=ranked[1]
        val exp=score(templates.straight)
        val reason=when {
            grayRatio>templates.grayCoreLimit->"GRAY_BRANCH_OR_OTHER_CONTENT"
            first.score<.99->"LOW_SIMILARITY"
            first.score-second.score<.71->"LOW_MARGIN"
            exp.score>=.99 && exp.score>first.score->"EXPERIMENTAL_STRAIGHT_ONLY"
            else->"ACCEPT"
        }
        val turn=if(reason!="ACCEPT")VisualTurn.UNKNOWN else if(first.semantic=="left")VisualTurn.LEFT else VisualTurn.RIGHT
        return VisualClassification(turn,reason,first,second,exp,packed,ratio,grayRatio)
    }
}
