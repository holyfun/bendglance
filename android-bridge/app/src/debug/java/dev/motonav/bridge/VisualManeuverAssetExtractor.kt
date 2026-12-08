package dev.motonav.bridge
import kotlin.math.*

data class BitmapExtraction(val asset:VisualBitmapAsset?,val reason:String,val primaryPixels:Int=0,val secondaryPixels:Int=0,val processingMs:Double=0.0)
/** 图像结构提取，不加载模板、不推断动作类型；不负责前台/导航资格。 */
object VisualManeuverAssetExtractor {
 private data class Component(val pixels:IntArray,val edge:Boolean)
 private fun components(mask:BooleanArray,w:Int,h:Int):List<Component>{
  val seen=BooleanArray(mask.size);val queue=IntArray(mask.size);val out=mutableListOf<Component>()
  for(start in mask.indices){if(!mask[start]||seen[start])continue;var n=1;var read=0;var edge=false;queue[0]=start;seen[start]=true
   while(read<n){val i=queue[read++];val x=i%w;val y=i/w;edge=edge||x==0||x==w-1||y==0||y==h-1
    fun visit(v:Int){if(mask[v]&&!seen[v]){seen[v]=true;queue[n++]=v}}
    if(x>0)visit(i-1);if(x<w-1)visit(i+1);if(y>0)visit(i-w);if(y<h-1)visit(i+w)
   };out.add(Component(queue.copyOf(n),edge))
  };return out.sortedByDescending{it.pixels.size}
 }
 private fun bounds(cc:IntArray,w:Int)=intArrayOf(cc.minOf{it%w},cc.minOf{it/w},cc.maxOf{it%w}+1,cc.maxOf{it/w}+1)
 fun extract(rgb:IntArray,w:Int,h:Int,size:Int=64,startupGuidance:Boolean=false):BitmapExtraction{
  val started=System.nanoTime();fun no(reason:String)=BitmapExtraction(null,reason,processingMs=(System.nanoTime()-started)/1e6)
  if(w<=0||h<=0||w.toLong()*h!=rgb.size.toLong()||rgb.size>1000000||size !in setOf(64,80,100))return no("INVALID_ROI")
  val white=BooleanArray(rgb.size);val gray=BooleanArray(rgb.size)
  for(i in rgb.indices){val c=rgb[i];val r=c ushr 16 and 255;val g=c ushr 8 and 255;val b=c and 255;val low=minOf(r,g,b);val high=maxOf(r,g,b)
   white[i]=low>=210&&high-low<=50
   gray[i]=(low>=55&&high<=200&&high-low<=60)||(r in 45..200&&g in 75..200&&b>=g&&b-r>=35)
  }
  val ratio=white.count{it}.toDouble()/rgb.size;if(ratio<.025||ratio>.55)return no("WHITE_CONTENT_UNREADABLE")
  val allWhites=components(white,w,h)
  val whites=allWhites.filter{!it.edge&&it.pixels.size>=10};if(whites.isEmpty())return no("PRIMARY_CLIPPED_OR_MISSING")
  val main=whites[0].pixels;val box=bounds(main,w);
  val rowLeft=IntArray(h){w};val rowRight=IntArray(h){-1};val columnTop=IntArray(w){h}
  for(i in main){val x=i%w;val y=i/w;rowLeft[y]=minOf(rowLeft[y],x);rowRight[y]=maxOf(rowRight[y],x);columnTop[x]=minOf(columnTop[x],y)}
  // “请行驶到…”的圆环和箭头头部是独立白色组件。只保留与主组件包围盒
  // 重叠且同处一行的复合图形；不把任意旁边文字并进资产，不推断right语义。
  val compound=if(startupGuidance)whites.drop(1).filter {cc->val b=bounds(cc.pixels,w)
   cc.pixels.size>=maxOf(30.0,main.size*.15) && b[0]<box[2] && b[2]>box[0] &&
    b[1]>=box[1] && b[3]<=box[3]
  } else emptyList()
  if(compound.size>1)return no("AMBIGUOUS_EXTRA_WHITE_CONTENT")
  if(allWhites.any{cc->cc.edge&&cc.pixels.size>=30&&bounds(cc.pixels,w).let{it[0]<box[2]&&it[2]>box[0]&&it[1]<box[3]+40&&it[3]>box[1]-40}})return no("PRIMARY_OR_SIGNIFICANT_WHITE_CLIPPED")
  val keep=BooleanArray(rgb.size);main.forEach{keep[it]=true}
  for(cc in whites.drop(1)){val b=bounds(cc.pixels,w)
   // 隧道等主图形的内部线条/底部道路可能独立连通，但完整位于主轮廓中。
   // 只保留原图内部结构；旁侧距离/文字仍走歧义拒绝，不产生动作枚举。
   val enclosed=b[0]>=box[0]&&b[2]<=box[2]&&b[1]>=box[1]&&b[3]<=box[3]&&
    cc.pixels.all {i->val x=i%w;val y=i/w;x>rowLeft[y]&&x<rowRight[y]&&y>columnTop[x]}
   if(cc in compound || enclosed || (b[0]>=box[0]&&b[2]<=box[2]&&b[1]>=box[3]&&b[1]-box[3]<=40))cc.pixels.forEach{keep[it]=true}
   else if(cc.pixels.size>=maxOf(30.0,main.size*.15))return no("AMBIGUOUS_EXTRA_WHITE_CONTENT")
  }
  val secondary=BooleanArray(rgb.size)
  for(cc in components(gray,w,h)){if(cc.pixels.size<10)continue;val b=bounds(cc.pixels,w)
   val overlap=b[0]<box[2]&&b[2]>box[0]&&b[1]<box[3]&&b[3]>box[1]
   if(cc.edge){if(overlap)return no("BACKGROUND_ENTERING_PRIMARY_REGION");continue}
   if(b[0]<box[2]+24&&b[2]>box[0]-24&&b[1]<box[3]+24&&b[3]>box[1]-24)cc.pixels.forEach{secondary[it]=true}
  }
  val all=keep.indices.filter{keep[it]||secondary[it]}.toIntArray();val crop=bounds(all,w);val sw=crop[2]-crop[0];val sh=crop[3]-crop[1]
  val scale=min((size-8).toDouble()/sw,(size-8).toDouble()/sh);val nw=maxOf(1,(sw*scale).roundToInt());val nh=maxOf(1,(sh*scale).roundToInt())
  val packed=ByteArray(size*size/4);val ox=(size-nw)/2;val oy=(size-nh)/2;var prim=0;var sec=0
  for(y in 0 until nh)for(x in 0 until nw){val sx=minOf(sw-1,((x+.5)*sw/nw).toInt())+crop[0];val sy=minOf(sh-1,((y+.5)*sh/nh).toInt())+crop[1];val i=sy*w+sx
   val v=if(keep[i])1 else if(secondary[i])2 else 0
   if(v==1)prim++;if(v==2)sec++;VisualAssetIdentity.setPixel(packed,size,x+ox,y+oy,v)
  }
  return BitmapExtraction(VisualBitmapAsset(size,packed),"AVAILABLE",prim,sec,(System.nanoTime()-started)/1e6)
 }
}
object VisualAssetIdentity {
 fun pixel(b:ByteArray,size:Int,x:Int,y:Int):Int{val i=y*size+x;return b[i/4].toInt() ushr (6-2*(i%4)) and 3}
 fun setPixel(b:ByteArray,size:Int,x:Int,y:Int,v:Int){require(x in 0 until size&&y in 0 until size&&v in 0..3);val i=y*size+x;val shift=6-2*(i%4);b[i/4]=((b[i/4].toInt() and (3 shl shift).inv()) or (v shl shift)).toByte()}
 fun reusable(reference:VisualBitmapAsset,next:VisualBitmapAsset):Boolean{
  if(reference.size!=next.size)return false;val a=reference.bytes;val b=next.bytes;if(a.contentEquals(b))return true
  val s=reference.size;var changed=0
  for(y in 0 until s)for(x in 0 until s){val av=pixel(a,s,x,y);val bv=pixel(b,s,x,y);if(av==bv)continue
   if(av==2||bv==2||av==3||bv==3||++changed>s*s/1024)return false
   // 只能忽略边缘抗锯齿变化，主路径内部缺洞不能被去重吞掉。
   fun boundary(data:ByteArray):Boolean{var inside=false;var outside=false
    for(dy in -1..1)for(dx in -1..1){val xx=x+dx;val yy=y+dy;val v=if(xx in 0 until s&&yy in 0 until s)pixel(data,s,xx,yy) else 0;if(v==1)inside=true else outside=true}
    return inside&&outside
   }
   if(!boundary(a)||!boundary(b))return false
  };return true
 }
}
