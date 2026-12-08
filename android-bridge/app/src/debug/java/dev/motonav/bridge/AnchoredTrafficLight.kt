package dev.motonav.bridge

import kotlin.math.*

/** 原生帧只读视图。调用方持有Image lease；不保存全屏，不建立截图流。 */
class NavigationPixels(val width:Int,val height:Int,val pixel:(Int,Int)->Int)
data class TrafficVisual(val phase:String,val seconds:Int?,val reason:String,
    val marker:VisualRect?=null,val primary:VisualRect?=null,val digitRegion:VisualRect?=null,val secondaryCount:Int=0,
    val candidates:List<TrafficLightCandidate> = emptyList(),val phaseRegion:VisualRect?=null)
data class TrafficLightCandidate(val phase:String,val seconds:Int?,val reason:String,
    val bounds:VisualRect,val digitRegion:VisualRect?=null,val phaseRegion:VisualRect?=null)

/** 首版仅识别彩色圆形灯提示与七段数字；它是主视觉候选，不是路口关联。 */
object AnchoredTrafficLight {
    private data class Blob(val rect:VisualRect,val count:Int)
    private const val BLOB_GRID_STEP=4
    private val patterns=intArrayOf(0x3f,0x06,0x5b,0x4f,0x66,0x6d,0x7d,0x07,0x7f,0x6f)
    private fun red(v:Int):Boolean {val r=v shr 16 and 255;val g=v shr 8 and 255;val b=v and 255;return r>150&&g<85&&r-b>80}
    private fun green(v:Int):Boolean {val r=v shr 16 and 255;val g=v shr 8 and 255;val b=v and 255;return g>115&&g-r>40&&g-b>10}
    private fun unsupportedPhase(v:Int):Boolean {val r=v shr 16 and 255;val g=v shr 8 and 255;val b=v and 255
        return r>160&&g in 85..215&&b<80&&r>g}
    private fun blue(v:Int):Boolean {val r=v shr 16 and 255;val g=v shr 8 and 255;val b=v and 255;return b>150&&b-r>70&&b-g>20&&r<110&&g in 45..200}
    private fun vehicleBlue(v:Int):Boolean {val r=v shr 16 and 255;val g=v shr 8 and 255;val b=v and 255
        // 实机方向/定位动画把原蓝箭头染成青色；仅车辆检测使用，拖图按钮规则不变。
        return r<110&&b>115&&b-r>70&&g-r>40&&g in 45..240&&b>=g*.75}
    private fun tintedBase(v:Int):Boolean {val r=v shr 16 and 255;val g=v shr 8 and 255;val b=v and 255
        return minOf(r,g,b)>95&&maxOf(r,g,b)>200&&maxOf(r,g,b)-minOf(r,g,b)<155&&b>=r&&g>=r}
    private fun gray(v:Int):Boolean {val a=intArrayOf(v shr 16 and 255,v shr 8 and 255,v and 255);return a.max()-a.min()<22&&a.min() in 60..165}
    private fun white(v:Int):Boolean {val a=intArrayOf(v shr 16 and 255,v shr 8 and 255,v and 255);return a.min()>210&&a.max()-a.min()<45}
    private fun roundedCarrier(p:NavigationPixels,r:VisualRect,carrier:(Int)->Boolean,minAspect:Double=1.5):Boolean {
        val padY=maxOf(r.width,r.height)
        val left=maxOf(0,r.left-r.width);val top=maxOf(0,r.top-padY)
        val right=minOf(p.width,r.right+r.width);val bottom=minOf(p.height,r.bottom+padY)
        val w=(right-left+3)/4;val h=(bottom-top+3)/4
        val mask=BooleanArray(w*h);var seed=-1;var nearest=Double.MAX_VALUE
        val cx=(r.left+r.right)/2.0;val cy=(r.top+r.bottom)/2.0
        for(y in 0 until h)for(x in 0 until w) {
            val px=left+x*4;val py=top+y*4;val v=p.pixel(px,py)
            val glyph=px in r.left until r.right&&py in r.top until r.bottom&&(blue(v)||vehicleBlue(v))
            mask[y*w+x]=carrier(v)||glyph
            if(glyph){val d=(px-cx).pow(2)+(py-cy).pow(2);if(d<nearest){nearest=d;seed=y*w+x}}
        }
        if(seed<0)return false
        val seen=BooleanArray(mask.size);val queue=IntArray(mask.size);queue[0]=seed;seen[seed]=true
        var count=1;var head=0;var l=w;var t=h;var rr=0;var b=0
        while(head<count) {
            val i=queue[head++];val x=i%w;val y=i/w
            l=minOf(l,x);t=minOf(t,y);rr=maxOf(rr,x);b=maxOf(b,y)
            fun add(j:Int){if(mask[j]&&!seen[j]){seen[j]=true;queue[count++]=j}}
            if(x>0)add(i-1);if(x<w-1)add(i+1);if(y>0)add(i-w);if(y<h-1)add(i+w)
        }
        val bw=rr-l+1
        // 白色道路细线/指南针文字可与透明底座接触；只去掉上下窄附属部，
        // 灰色整条道路仍保留矩形轮廓，并由填充/四角检查拒绝。
        fun rowCount(y:Int)=(l..rr).count {seen[y*w+it]}
        while(t<b&&rowCount(t)<bw*.35)t++
        while(t<b&&rowCount(b)<bw*.35)b--
        val bh=b-t+1;val clipped=l==0||rr==w-1||t==0||b==h-1
        val retained=(t..b).sumOf(::rowCount)
        if(clipped||bw*4<r.width*1.1||bh*4<r.height*.75||bw.toDouble()/bh !in minAspect..4.5||
            retained.toDouble()/(bw*bh) !in .55.. .90)return false
        var corners=0;var occupied=0
        val cw=maxOf(1,bw/5);val ch=maxOf(1,bh/5)
        for(y in t..b)for(x in l..rr)if((x<l+cw||x>rr-cw)&&(y<t+ch||y>b-ch)) {
            corners++;if(seen[y*w+x])occupied++
        }
        return corners>0&&occupied.toDouble()/corners<.45
    }
    private val carrierDirections=Array(32) {i->
        val angle=(i+.5)*PI/16
        cos(angle) to sin(angle)
    }
    private val carrierAspects=doubleArrayOf(2.0,2.5,3.0,3.5,4.0)
    private val compactCarrierAspects=doubleArrayOf(1.0,1.25,1.5)
    /** 当前帧的局部闭合轮廓证据，不依赖上帧marker或灯。
     * 亮暗动画会令底座与地图浅色内容连通，或令蓝glyph只剩中部。
     * 因此搜索尺度同时参考viewport；不能直接放宽整块道路的clipping/四角检查。
     * 内圈至少28/32点属于底座/箭头，外圈至少25/32点有35级亮度落差，
     * 且四个象限各至少4点，四角至少三角在底座外；矩形道路和无底座线路不能仅凭颜色通过。
     */
    private fun carrierOrGlyphAt(p:NavigationPixels,x:Int,y:Int,carrier:(Int)->Boolean):Boolean {
        if(x !in 0 until p.width||y !in 0 until p.height)return false
        val v=p.pixel(x,y)
        return carrier(v)||blue(v)||vehicleBlue(v)
    }
    private fun localCarrierContour(p:NavigationPixels,r:VisualRect,carrier:(Int)->Boolean):Boolean {
        val step=maxOf(2,p.width/270)
        val glyphX=(r.left+r.right)/2;val glyphY=(r.top+r.bottom)/2
        val centerPad=(p.width*.025).toInt()
        // 普通HUD为近圆形底座；车道HUD为扁椭圆。两者共用当前帧轮廓证明，
        // 不能把普通蓝glyph的宽高比例当成扁椭圆底座比例。
        val compact=r.width.toDouble()/r.height<=1.5
        val aspects=if(compact)compactCarrierAspects+carrierAspects else carrierAspects
        val minRadius=maxOf((r.width*.55).toInt(),(p.width*if(compact).035 else .06).toInt())
        val maxRadius=minOf((r.width*2.2).toInt(),(p.width*.13).toInt())
        fun low(v:Int)=minOf(v shr 16 and 255,v shr 8 and 255,v and 255)
        for(cx in glyphX-centerPad..glyphX+centerPad step step)
            for(cy in glyphY..glyphY+(p.height*.016).toInt() step step)
                for(rx in minRadius..maxRadius step step)for(aspect in aspects) {
                    val ry=rx/aspect
                    val topOverhang=if(aspect<2.0).6 else .3
                    if(cy-ry<r.top-r.height*topOverhang || cy+ry<r.bottom || abs(cx-glyphX)>rx*.3)continue
                    if(cx-rx*1.18<0||cx+rx*1.18>=p.width||cy-ry*1.18<0||cy+ry*1.18>=p.height)continue
                    var inner=0;var edges=0;val quadrants=IntArray(4)
                    for(i in carrierDirections.indices) {
                        val (dx,dy)=carrierDirections[i]
                        val v=p.pixel((cx+rx*dx*.85).toInt(),(cy+ry*dy*.85).toInt())
                        val outside=p.pixel((cx+rx*dx*1.18).toInt(),(cy+ry*dy*1.18).toInt())
                        val inside=carrier(v)||blue(v)||vehicleBlue(v)
                        if(inside)inner++
                        if(inside&&low(outside)<=low(v)-35&&!blue(outside)&&!vehicleBlue(outside)) {
                            edges++;quadrants[i/8]++
                        }
                        val remaining=carrierDirections.size-i-1
                        if(inner+remaining<28||edges+remaining<25)break
                    }
                    if(inner>=28&&edges>=25&&quadrants.all {it>=4}) {
                        var clearCorners=0
                        for(sx in intArrayOf(-1,1))for(sy in intArrayOf(-1,1)) {
                            val v=p.pixel((cx+sx*rx*.9).toInt(),(cy+sy*ry*.9).toInt())
                            if(!carrier(v)&&!blue(v)&&!vehicleBlue(v))clearCorners++
                        }
                        if(clearCorners>=3) {
                            // 道路矩形也能伪造单圈明暗边界；验证椭圆截面的宽度随纵向位置变化。
                            // 采样的是当前候选中心的连通载体，允许背景连接导致的局部扩张。
                            val profile=IntArray(9)
                            var profileOk=true
                            for(pi in profile.indices) {
                                val frac=-.85+pi*.2125
                                val yy=(cy+ry*frac).toInt()
                                if(yy !in 0 until p.height || !carrierOrGlyphAt(p,cx,yy,carrier)) {profileOk=false;break}
                                var xl=cx;var xr=cx
                                while(xl>0&&carrierOrGlyphAt(p,xl-1,yy,carrier))xl--
                                while(xr<p.width-1&&carrierOrGlyphAt(p,xr+1,yy,carrier))xr++
                                profile[pi]=xr-xl+1
                            }
                            if(profileOk) {
                                val minProfile=profile.minOrNull()?:0
                                val maxProfile=profile.maxOrNull()?:0
                                if(maxProfile>0 && maxProfile-minProfile >= maxOf(24,(maxProfile*.18).toInt()))return true
                            }
                        }
                    }
                }
        return false
    }
    private fun flatCarrier(p:NavigationPixels,r:VisualRect):Boolean {
        // 暗动画只剩蓝glyph中部，比例不再代表底座；底座仍必须独立通过轮廓验证。
        fun low(v:Int)=minOf(v shr 16 and 255,v shr 8 and 255,v and 255)
        fun carrier(v:Int):Boolean {val a=v shr 16 and 255;val b=v shr 8 and 255;val c=v and 255
            return minOf(a,b,c)>=70&&maxOf(a,b,c)>=120&&maxOf(a,b,c)-minOf(a,b,c)<=100&&c>=a&&b>=a-10}
        fun flank(y:Int,side:Int):Boolean {
            var n=0;var brightness=0
            for(i in 0..r.width step 4) {
                val x=if(side<0)r.left-4-i else r.right+i
                if(x !in 0 until p.width || y !in 0 until p.height)return false
                val v=p.pixel(x,y)
                if(carrier(v)) {if(n==0&&i>r.width*.5)return false;n++;brightness+=low(v)}
                else if(n>=maxOf(3,r.width/40))return low(v)<=brightness/n-35
                else {n=0;brightness=0}
            }
            return false
        }
        // 车道视角椭圆底座在动画中变暗：当前帧两侧底座与外部均需有独立对比。
        // 不使用旧坐标；没有底座的蓝线路/箭头仍无资格。
        return listOf(.35,.5,.65).any {f->val y=r.top+(r.height*f).toInt();flank(y,-1)&&flank(y,1)}&&(roundedCarrier(p,r,::carrier)||localCarrierContour(p,r,::carrier))
    }
    /** 亮暗动画与昼夜地图下都验证当前底座的局部边缘，不要求底座始终呈白色。 */
    private fun relativeCompactCarrier(p:NavigationPixels,r:VisualRect):Boolean {
        if(r.width.toDouble()/r.height>1.5)return false
        val step=maxOf(2,p.width/270);val gx=(r.left+r.right)/2;val gy=(r.top+r.bottom)/2
        val pad=(p.width*.025).toInt()
        fun light(x:Int,y:Int):Int {val v=p.pixel(x,y);return ((v shr 16 and 255)+(v shr 8 and 255)+(v and 255))/3}
        for(cx in gx-pad..gx+pad step step)for(cy in gy..gy+(p.height*.016).toInt() step step)
            for(rx in maxOf((r.width*.55).toInt(),(p.width*.035).toInt())..minOf((r.width*2.2).toInt(),(p.width*.13).toInt()) step step)
                for(aspect in compactCarrierAspects) {
                    val ry=rx/aspect
                    if(cy-ry<r.top-r.height*.6||cy+ry<r.bottom||abs(cx-gx)>rx*.3)continue
                    if(cx-rx*1.18<0||cx+rx*1.18>=p.width||cy-ry*1.18<0||cy+ry*1.18>=p.height)continue
                    var edges=0;val quadrants=IntArray(4)
                    for(i in carrierDirections.indices) {
                        val (dx,dy)=carrierDirections[i]
                        // 边缘必须集中在拟合圆周附近；过宽采样环会把矩形的
                        // 直边/四角混成椭圆轮廓。
                        val inner=light((cx+rx*dx*.9).toInt(),(cy+ry*dy*.9).toInt())
                        val outer=light((cx+rx*dx*1.1).toInt(),(cy+ry*dy*1.1).toInt())
                        if(inner>=70&&inner-outer>=12){edges++;quadrants[i/8]++}
                        if(edges+carrierDirections.size-i-1<23)break
                    }
                    if(edges<23||quadrants.any {it<4})continue
                    var corners=0
                    for(sx in intArrayOf(-1,1))for(sy in intArrayOf(-1,1))
                        if(light((cx+sx*rx*.6).toInt(),(cy+sy*ry*.6).toInt())-
                            light((cx+sx*rx*.9).toInt(),(cy+sy*ry*.9).toInt())>=12)corners++
                    if(corners>=3)return true
                }
        return false
    }
    private fun blobs(p:NavigationPixels,region:VisualRect,predicate:(Int)->Boolean):List<Blob> {
        val step=BLOB_GRID_STEP;val w=p.width/step;val h=p.height/step
        val mask=BooleanArray(w*h);val seen=BooleanArray(w*h);val queue=IntArray(w*h)
        for(y in maxOf(0,region.top/step) until minOf(h,region.bottom/step))for(x in maxOf(0,region.left/step) until minOf(w,region.right/step))
            mask[y*w+x]=predicate(p.pixel(x*step,y*step))
        val out=mutableListOf<Blob>()
        for(start in mask.indices)if(mask[start]&&!seen[start]) {
            var tail=1;var head=0;queue[0]=start;seen[start]=true
            var l=w;var t=h;var r=0;var b=0
            while(head<tail) {
                val i=queue[head++];val x=i%w;val y=i/w;l=minOf(l,x);r=maxOf(r,x);t=minOf(t,y);b=maxOf(b,y)
                fun next(j:Int){if(j in mask.indices&&mask[j]&&!seen[j]){seen[j]=true;queue[tail++]=j}}
                if(x>0)next(i-1);if(x<w-1)next(i+1);if(y>0)next(i-w);if(y<h-1)next(i+w)
            }
            if(tail>=8)out.add(Blob(VisualRect(l*step,t*step,(r+1)*step,(b+1)*step),tail*step*step))
        }
        return out
    }
    private fun vehicle(p:NavigationPixels):VisualRect? {
        val region=VisualRect((p.width*.18).toInt(),(p.height*.50).toInt(),(p.width*.82).toInt(),(p.height*.85).toInt())
        fun candidates(color:(Int)->Boolean)=blobs(p,region,color).filter {b->
            val r=b.rect
            // 亮暗动画会仅留下窄的蓝色核心；glyph比例不能代替底座形状。
            // 保留尺寸/填充过滤，身份由下方当前帧底座轮廓独立证明。
            if(r.width !in (p.width*.035).toInt()..(p.width*.18).toInt() || r.height !in (p.height*.008).toInt()..(p.height*.045).toInt())return@filter false
            val area=r.width*r.height; if(b.count.toDouble()/area !in .22.. .85)return@filter false
            // 所有颜色都必须证明当前底座；“周围有白色”不能让路线描边跳过身份验证。
            roundedCarrier(p,r,::white,.85)||flatCarrier(p,r)||relativeCompactCarrier(p,r)
        }.map {it.rect}
        // 各颜色独立分割并证明底座，再合并同一物理车标；不能先合并像素，
        // 否则青色地图内容可能与蓝glyph连成整段路线。
        val verified=candidates(::blue)+candidates(::vehicleBlue)+candidates(::gray)
        fun sameMarker(a:VisualRect,b:VisualRect):Boolean {
            val overlap=maxOf(0,minOf(a.right,b.right)-maxOf(a.left,b.left)).toLong()*
                maxOf(0,minOf(a.bottom,b.bottom)-maxOf(a.top,b.top))
            val smaller=minOf(a.width.toLong()*a.height,b.width.toLong()*b.height)
            val larger=maxOf(a.width.toLong()*a.height,b.width.toLong()*b.height)
            if(overlap<smaller*.8)return false
            if(larger<=smaller*3)return true
            // 多色分割共用4px栅格：同一底座的内嵌glyph在动画中会刚好跨过面积上限。
            // 仅完全包含时容许大框每轴一个采样格的边界误差；不扩大任意重叠候选的范围。
            // 各候选此前仍须独立证明当前底座，分离车标及道路分支不会由此合并。
            if(overlap!=smaller)return false
            val outer=if(a.width.toLong()*a.height>=b.width.toLong()*b.height)a else b
            val minimumOuterArea=(outer.width-BLOB_GRID_STEP).coerceAtLeast(0).toLong()*
                (outer.height-BLOB_GRID_STEP).coerceAtLeast(0)
            return minimumOuterArea<=smaller*3
        }
        val distinct=mutableListOf<VisualRect>()
        for(r in verified)if(distinct.none {sameMarker(it,r)})distinct.add(r)
        // 多个不同底座仍拒判；不靠“最低/最近”、历史坐标或旧灯消除歧义。
        return distinct.singleOrNull()
    }
    fun detect(p:NavigationPixels,detached:Boolean=false):TrafficVisual {
        if(p.width<360||p.height<=p.width||p.width.toLong()*p.height>8_000_000)return TrafficVisual("NONE",null,"VIEWPORT_UNSUPPORTED")
        if(detached || detachedFooter(p))return TrafficVisual("NONE",null,"MAP_DETACHED")
        val marker=vehicle(p) ?: return TrafficVisual("NONE",null,"VEHICLE_MARKER_UNCONFIRMED")
        val region=VisualRect((p.width*.06).toInt(),(p.height*.18).toInt(),(p.width*.94).toInt(),marker.top)
        val candidates=mutableListOf<Pair<String,Blob>>()
        for((phase,color) in listOf("RED" to ::red,"GREEN" to ::green,"UNKNOWN" to ::unsupportedPhase))
            candidates.addAll(blobs(p,region,color).filter {b->
                val r=b.rect;val aspect=r.width.toDouble()/r.height;val fill=b.count.toDouble()/(r.width*r.height)
                r.width in (p.width*.065).toInt()..(p.width*.15).toInt() && aspect in .78..1.25 && fill in .28.. .88
            }.map {phase to it})
        val mx=(marker.left+marker.right)/2.0;val my=marker.top.toDouble()
        // 实机绿灯动画中，外环与内部同色箭头可能是不相连的组件。
        // 仅完整嵌套、近同心且显著更小的同色组件归入外环；分离/异色仍保留歧义。
        val distinct=candidates.filter { (phase,inner)->
            candidates.none { (otherPhase,outer)->
                val a=inner.rect;val b=outer.rect
                phase==otherPhase && inner!==outer &&
                    a.left>b.left && a.top>b.top && a.right<b.right && a.bottom<b.bottom &&
                    a.width.toLong()*a.height<=b.width.toLong()*b.height*.65 &&
                    abs((a.left+a.right)-(b.left+b.right))<=b.width*.2 &&
                    abs((a.top+a.bottom)-(b.top+b.bottom))<=b.height*.2
            }
        }
        val sorted=distinct.sortedBy {(_,b)->val x=(b.rect.left+b.rect.right)/2.0;val y=(b.rect.top+b.rect.bottom)/2.0;(x-mx).pow(2)+(y-my).pow(2)}
        if(sorted.isEmpty())return TrafficVisual("NONE",null,"NO_PRIMARY_LIGHT",marker)
        val all=sorted.map { (phase,blob)->readLamp(p,phase,blob.rect,marker,sorted.size-1) }
        val primary=all.first()
        val candidatesRead=all.map {TrafficLightCandidate(it.phase,it.seconds,it.reason,it.primary!!,it.digitRegion,it.phaseRegion)}
        if(sorted.size>1) {
            fun distance(b:Blob)=hypot((b.rect.left+b.rect.right)/2.0-mx,(b.rect.top+b.rect.bottom)/2.0-my)
            if(distance(sorted[1].second)-distance(sorted[0].second)<primary.primary!!.width*.25)
                return primary.copy(phase="UNKNOWN",seconds=null,reason="PRIMARY_LIGHT_AMBIGUOUS",candidates=candidatesRead)
        }
        return primary.copy(candidates=candidatesRead)
    }
    private fun readLamp(p:NavigationPixels,phase:String,light:VisualRect,marker:VisualRect,secondaryCount:Int):TrafficVisual {
        if(phase=="UNKNOWN")return TrafficVisual("UNKNOWN",null,"PRIMARY_PHASE_UNSUPPORTED",marker,light,secondaryCount=secondaryCount)
        val h=light.height
        fun capsule(side:Int):VisualRect? {
            val start=if(side>0)light.right+h/15 else light.left-h/15
            var last=start;var darkColumns=0
            for(i in 0 until (h*1.7).toInt()) {
                val x=start+side*i;if(x !in 0 until p.width)break
                var dark=0
                for(y in listOf(light.top+h/20,light.bottom-h/20-1)) {
                    val v=p.pixel(x,y);if(maxOf(v shr 16 and 255,v shr 8 and 255,v and 255)<110)dark++
                }
                if(dark<2) {if(darkColumns>=3)break else return null}
                darkColumns++;last=x
            }
            if(darkColumns<h/8)return null
            return VisualRect(minOf(start,last),light.top+h/10,maxOf(start,last)+1,light.bottom-h/10)
        }
        fun rim(c:VisualRect,y:Int,top:Boolean):Boolean {
            val l=c.left+c.width/4;val r=c.right-c.width/8
            if(r<=l)return false
            return (maxOf(0,y-h/12)..minOf(p.height-1,y+h/12)).any {py->
                (l until r).count {x->
                    val v=p.pixel(x,py);val channels=intArrayOf(v shr 16 and 255,v shr 8 and 255,v and 255)
                    if(top)white(v) else channels.min()>60&&channels.max()-channels.min()<30
                }>=(r-l)*.6
            }
        }
        // 两种实机模板：数字置于灯旁黑胶囊，或置于圆灯内部。避开外环及连接线。
        val inside=VisualRect(light.left+(light.width*.14).toInt(),light.top+(h*.18).toInt(),
            light.right-(light.width*.14).toInt(),light.bottom-(h*.18).toInt())
        // 地图深色背景也可能被capsule()粗定位到；先证明有相连数字框再读字。
        // 数字框需有足够宽度和上沿描边；真实旧样本的下沿可与地图融合，不能一律要求。
        // 无数字的GREEN相位证明仍在下方保留原上下边框规则。
        val capsules=listOfNotNull(capsule(-1),capsule(1)).filter {c->
            c.width>=h*.65&&rim(c,light.top,true)
        }
        val values=(listOf(inside)+capsules).mapNotNull {r->digits(p,r,phase)?.let {it to r}}
        if(values.size!=1) {
            // 数字不是phase本身。当前绿圆环 + 有上下描边的相连胶囊独立证明绿灯；
            // 普通绿色POI/路线图形没有该模板时仍拒判，不借用历史数字。
            val cx=(light.left+light.right)/2.0;val cy=(light.top+light.bottom)/2.0
            val ring=(0 until 12).count {i->
                val angle=i*PI/6
                (42..49).any {r->
                    val x=(cx+cos(angle)*light.width*r/100).toInt().coerceIn(0,p.width-1)
                    val y=(cy+sin(angle)*light.height*r/100).toInt().coerceIn(0,p.height-1)
                    green(p.pixel(x,y))
                }
            }
            val capsuleProof=capsules.firstOrNull {rim(it,light.bottom,false)}
            val greenPhase=phase=="GREEN"&&ring>=10&&capsuleProof!=null
            val phaseRegion=if(greenPhase)VisualRect(minOf(light.left,capsuleProof!!.left),light.top-h/12,
                maxOf(light.right,capsuleProof.right),light.bottom+h/12) else null
            return TrafficVisual(if(greenPhase)"GREEN" else "UNKNOWN",null,
                if(greenPhase) {if(values.isEmpty())"GREEN_TIMER_UNREADABLE" else "GREEN_TIMER_AMBIGUOUS"}
                else if(values.isEmpty())"COUNTDOWN_UNREADABLE" else "COUNTDOWN_AMBIGUOUS",marker,light,secondaryCount=secondaryCount,phaseRegion=phaseRegion)
        }
        return TrafficVisual(phase,values.single().first,"PRIMARY_TRAFFIC_LIGHT_VISUAL_CANDIDATE",marker,light,values.single().second,secondaryCount)
    }
    private fun detachedFooter(p:NavigationPixels):Boolean {
        // Verified “继续导航” blue text in the central white footer; normal ETA is dark.
        // Conservative visual obstruction signal, not OCR or a permanent child/path identifier.
        var count=0
        for(y in (p.height*.90).toInt() until (p.height*.97).toInt() step 2)
            for(x in (p.width*.28).toInt() until (p.width*.74).toInt() step 2)if(blue(p.pixel(x,y)))count++
        return count*4>p.width*p.height*.0005
    }
    private fun digits(p:NavigationPixels,r:VisualRect,phase:String):Int? {
        if(r.width<=0||r.height<=0)return null
        val mask=BooleanArray(r.width*r.height);val cols=IntArray(r.width)
        for(y in 0 until r.height)for(x in 0 until r.width) {
            val v=p.pixel(r.left+x,r.top+y);val red=v shr 16 and 255;val green=v shr 8 and 255;val blue=v and 255
            val on=(minOf(red,green,blue)>150 && maxOf(red,green,blue)>205) ||
                (phase=="GREEN" && red>80&&green>200&&blue>110) || (phase=="RED"&&red>200&&green>80&&blue>80)
            mask[y*r.width+x]=on;if(on)cols[x]++
        }
        val groups=mutableListOf<IntRange>();var start=-1
        for(x in cols.indices) {
            if(cols[x]>0&&start<0)start=x
            if(start>=0&&(cols[x]==0||x==cols.lastIndex)){val end=if(cols[x]==0)x-1 else x;groups.add(start..end);start=-1}
        }
        val usable=groups.filter {g->g.sumOf {cols[it]}>r.height/3}
        if(usable.size !in 1..3)return null
        val result=StringBuilder()
        for(g in usable) {
            var top=r.height;var bottom=-1
            for(y in 0 until r.height)for(x in g)if(mask[y*r.width+x]){top=minOf(top,y);bottom=maxOf(bottom,y)}
            val w=g.last-g.first+1;val h=bottom-top+1
            if(h<r.height*.55||h<=0||w>h*.85)return null
            if(w<h*.23){result.append('1');continue}
            fun fraction(x0:Double,y0:Double,x1:Double,y1:Double):Double {
                var n=0;var on=0
                for(y in (y0*h).toInt() until minOf(h,ceil(y1*h).toInt()))for(x in (x0*w).toInt() until minOf(w,ceil(x1*w).toInt())){
                    n++;if(mask[(top+y)*r.width+g.first+x])on++
                }
                return if(n==0)0.0 else on.toDouble()/n
            }
            val segments=listOf(doubleArrayOf(.18,0.0,.82,.18),doubleArrayOf(.72,.12,1.0,.46),doubleArrayOf(.72,.54,1.0,.88),
                doubleArrayOf(.18,.82,.82,1.0),doubleArrayOf(0.0,.54,.28,.88),doubleArrayOf(0.0,.12,.28,.46),doubleArrayOf(.18,.42,.82,.58))
            var bits=0
            segments.forEachIndexed {i,a->if(fraction(a[0],a[1],a[2],a[3])>.16)bits=bits or (1 shl i)}
            val digit=patterns.indexOf(bits);if(digit<0)return null;result.append(digit)
        }
        return result.toString().toIntOrNull()?.takeIf {it in 0..999}
    }
}
