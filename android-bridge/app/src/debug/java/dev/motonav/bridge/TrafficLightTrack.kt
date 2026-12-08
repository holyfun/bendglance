package dev.motonav.bridge

import kotlin.math.hypot

/** 实验视觉关联，绝非intersection identity；只存几何，不持有显示租期。 */
data class TrafficTrackSnapshot(val id:Long,val relativeBounds:VisualRect,val lastSeenElapsed:Long,val phase:String?=null,val deadline:Long?=null)
data class TrackedTrafficLight(val trackId:Long?,val visual:TrafficVisual,val producerMs:Long,val reason:String,val graceEligible:Boolean=false)
class TrafficLightTrack {
    companion object { const val MEMORY_MS=8000L }
    private var nextId=0L
    var snapshot:TrafficTrackSnapshot?=null;private set
    private data class Reacquire(val bounds:VisualRect,val phase:String,val deadline:Long,val at:Long,val count:Int)
    private var pending:Reacquire?=null
    fun reset(){snapshot=null;pending=null}
    fun cancelReacquire(){pending=null}
    fun confirmedReading(id:Long,phase:String,deadline:Long) {
        snapshot?.takeIf {it.id==id}?.let {snapshot=it.copy(phase=phase.uppercase(),deadline=deadline)}
    }
    private fun motion(a:VisualRect,b:VisualRect,limit:Double):Boolean {
        val da=maxOf(a.width,a.height).toDouble();val db=maxOf(b.width,b.height).toDouble()
        return da>0 && db/da in .6..1.6 && hypot((a.left+a.right-b.left-b.right)/2.0,
            (a.top+a.bottom-b.top-b.bottom)/2.0)<=maxOf(da,db)*limit
    }
    private fun relative(r:VisualRect,m:VisualRect):VisualRect {
        val x=(m.left+m.right)/2
        return VisualRect(r.left-x,r.top-m.top,r.right-x,r.bottom-m.top)
    }
    private fun nearby(a:VisualRect,b:VisualRect):Boolean {
        val da=maxOf(a.width,a.height).toDouble();val db=maxOf(b.width,b.height).toDouble()
        if(da<=0||db<=0||db/da !in .6..1.6)return false
        val distance=hypot((a.left+a.right-b.left-b.right)/2.0,(a.top+a.bottom-b.top-b.bottom)/2.0)
        return distance<=maxOf(da,db)*.75
    }
    private fun same(a:VisualRect,b:VisualRect):Boolean {
        if(!nearby(a,b))return false
        val overlap=maxOf(0,minOf(a.right,b.right)-maxOf(a.left,b.left)).toLong()*
            maxOf(0,minOf(a.bottom,b.bottom)-maxOf(a.top,b.top))
        val smaller=minOf(a.width.toLong()*a.height,b.width.toLong()*b.height)
        return overlap*2>=smaller
    }
    fun select(frame:TrafficVisual,at:Long):TrackedTrafficLight {
        val old=snapshot
        if(old!=null&&(at<old.lastSeenElapsed||at-old.lastSeenElapsed>=MEMORY_MS))reset()
        fun missing(reason:String,grace:Boolean=false)=TrackedTrafficLight(snapshot?.id,frame.copy(phase="NONE",seconds=null,
            reason=reason,primary=null,digitRegion=null,phaseRegion=null),at,reason,grace)
        if(frame.reason=="MAP_DETACHED"){reset();return missing("MAP_DETACHED")}
        val marker=frame.marker ?: run {pending=null;return missing(frame.reason)}
        val all=frame.candidates.ifEmpty {listOfNotNull(frame.primary?.let {
            TrafficLightCandidate(frame.phase,frame.seconds,frame.reason,it,frame.digitRegion,frame.phaseRegion)})}
            .filter {it.bounds.width>0&&it.bounds.height>0&&it.bounds.bottom<=marker.top}
        if(all.isEmpty()){pending=null;return missing(frame.reason)}
        val prior=snapshot
        val candidate=if(prior!=null) {
            val matches=all.filter {same(prior.relativeBounds,relative(it.bounds,marker))}
            if(matches.size!=1) {
                val reason=if(matches.isNotEmpty())"TRACK_ASSOCIATION_AMBIGUOUS"
                    else if(all.any {nearby(prior.relativeBounds,relative(it.bounds,marker))})"TRACK_SPATIAL_JUMP" else "TRACK_PRIMARY_UNSEEN"
                // Memory is not a publication lock. Reacquire only unique current evidence
                // consistent with the old phase/deadline and a bounded motion/scale trajectory.
                // Identity competition is spatial first. A distant opposite lamp is not
                // evidence about this identity; a nearby opposite is never grace eligible.
                val related=all.filter {motion(prior.relativeBounds,relative(it.bounds,marker),4.0)}
                val continuous=related.filter {it.phase==prior.phase && it.seconds!=null && prior.deadline!=null &&
                    kotlin.math.abs(at+it.seconds.toLong()*1000-prior.deadline)<=2000}
                val opposite=related.filter {it.phase in setOf("RED","GREEN") && it.phase!=prior.phase}
                val phaseChange=continuous.isEmpty() && related.size==1 && opposite.size==1
                val possible=if(phaseChange)opposite.filter {it.seconds!=null} else continuous
                if(matches.isNotEmpty() || possible.size!=1 || (!phaseChange && opposite.isNotEmpty())) {
                    pending=null;return missing(reason)
                }
                val next=possible.single();val b=relative(next.bounds,marker);val d=at+next.seconds!!.toLong()*1000
                val previous=pending
                val agrees=previous!=null && at-previous.at in 200..1200 && previous.phase==next.phase &&
                    kotlin.math.abs(previous.deadline-d)<=2000 && motion(previous.bounds,b,1.5)
                val count=if(agrees)previous!!.count+1 else 1
                pending=Reacquire(b,next.phase,d,at,count)
                if(count<3)return missing(reason,!phaseChange)
                val id=++nextId;snapshot=TrafficTrackSnapshot(id,b,at,next.phase,d);pending=null
                return TrackedTrafficLight(id,frame.copy(phase=next.phase,seconds=next.seconds,reason=next.reason,
                    primary=next.bounds,digitRegion=next.digitRegion,phaseRegion=next.phaseRegion),at,"TRACK_HANDOFF")
            }
            pending=null;matches.single()
        } else {
            if(frame.reason=="PRIMARY_LIGHT_AMBIGUOUS")return missing(frame.reason)
            all.minBy {hypot((it.bounds.left+it.bounds.right-marker.left-marker.right)/2.0,
                (it.bounds.top+it.bounds.bottom)/2.0-marker.top)}
        }
        val id=prior?.id ?: ++nextId
        val numeric=candidate.seconds?.takeIf {it>=0}?.let {at+it.toLong()*1000}
        val deadline=if(prior?.phase==candidate.phase && prior.deadline!=null && numeric!=null &&
            kotlin.math.abs(prior.deadline-numeric)>2000)prior.deadline else
            numeric ?: prior?.takeIf {it.phase==candidate.phase}?.deadline
        snapshot=TrafficTrackSnapshot(id,relative(candidate.bounds,marker),at,candidate.phase,deadline)
        return TrackedTrafficLight(id,frame.copy(phase=candidate.phase,seconds=candidate.seconds,reason=candidate.reason,
            primary=candidate.bounds,digitRegion=candidate.digitRegion,phaseRegion=candidate.phaseRegion),at,if(prior==null)"TRACK_NEW" else "TRACK_REASSOCIATED")
    }
}
