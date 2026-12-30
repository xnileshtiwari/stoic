package dev.stoic.journal

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.*

private const val WINDOW=10000L
internal fun windowStart(position:Long,duration:Long)=(position-WINDOW/2).coerceIn(0,(duration-WINDOW).coerceAtLeast(0))

// Resolve each bar against the active time map. A long recording costs the same
// number of draw calls as a short one. Gaps stay quiet even on long timelines.
internal fun Timeline.peakAt(ms:Long,width:Long):Int {
    val frame=ms*HZ/1000
    val index=slices.binarySearchBy(frame){it.output}
    val slice=slices.getOrNull(if(index<0)-index-2 else index)?:return 0
    val peaks=slice.clip.peaks
    if(peaks.isEmpty())return 0
    val start=slice.first+frame-slice.output
    val end=minOf(slice.first+slice.length,start+width*HZ/1000)
    val lo=(start*peaks.size/slice.clip.samples).toInt()
    val hi=(end*peaks.size/slice.clip.samples).toInt().coerceIn(lo+1,peaks.size)
    var high=0
    for(i in lo until hi)high=maxOf(high,peaks[i])
    return high
}


private data class Preview(val start:Long,val peaks:IntArray)
@Composable internal fun SeekWave(m:JournalModel,t:Timeline){
    val duration=maxOf(t.duration,1L)
    val span=minOf(WINDOW,duration)
    val identity=t.entry.id to t.filtered
    var drag by remember(identity){mutableStateOf<Long?>(null)}
    val pos=(drag?:m.position).coerceIn(0,duration)
    val accent=red
    val future=MaterialTheme.colorScheme.tertiary
    val faint=outline
    val tile=pos/WINDOW
    var preview by remember(identity){mutableStateOf<Preview?>(null)}
    var unavailable by remember(identity){mutableStateOf(false)}
    val pending=t.entry.pending
    LaunchedEffect(identity,pending,tile,m.preparingSpeech) {
        if(!pending || m.preparingSpeech)return@LaunchedEffect
        val at=maxOf(0,tile*WINDOW-WINDOW/2)
        if(tile>0)delay(90)
        try{
            preview=Preview(at,m.preview(t.entry.clips.first(),at,WINDOW*2))
            unavailable=false
        }catch(e:CancellationException){throw e}
        catch(_:Exception){unavailable=true}
    }
    val loading=pending && !unavailable && preview?.let{pos in it.start until it.start+WINDOW*2}!=true
    val motion=remember(identity){Animatable(pos.toFloat())}
    LaunchedEffect(pos,drag!=null,m.playing){
        if(drag==null && m.playing && pos-motion.value in 1f..350f)
            motion.animateTo(pos.toFloat(),tween(70,easing=LinearEasing))
        else motion.snapTo(pos.toFloat())
    }
    val current by rememberUpdatedState(pos)
    val total by rememberUpdatedState(duration)
    val visible by rememberUpdatedState(span)
    fun Modifier.scrub(overview:Boolean):Modifier=this
        .semantics {
            contentDescription=if(overview)"Seek recording" else "Scroll waveform"
            progressBarRangeInfo=ProgressBarRangeInfo(pos.toFloat()/duration,0f..1f)
            setProgress{m.seek((it*duration).toLong());true}
        }
        .pointerInput(identity,overview){
            detectTapGestures { p->
                val fraction=(p.x/size.width).coerceIn(0f,1f)
                val at=if(overview)(fraction*total).toLong() else windowStart(current,total)+(fraction*visible).toLong()
                m.seek(at)
            }
        }.pointerInput(identity,overview){
            var origin=0L
            var dx=0f
            detectHorizontalDragGestures(
                onDragStart={origin=current;dx=0f;drag=origin},
                onDragEnd={drag?.let{m.seek(it)};drag=null},onDragCancel={drag=null}
            ){change,delta->
                change.consume()
                dx+=delta
                drag=if(overview || total<=WINDOW)(change.position.x/size.width*total).toLong().coerceIn(0,total)
                    else (origin-(dx/size.width*visible).toLong()).coerceIn(0,total)
            }
        }
    Column(Modifier.fillMaxWidth().padding(horizontal=24.dp)){
        val previewData=preview
        val barWidth=if(pending)100L else maxOf(32L,span/100)
        val heightScale=remember(t,previewData){
            if(pending)maxOf(12,previewData?.peaks?.maxOrNull()?:1)
            else maxOf(12,t.entry.clips.maxOfOrNull{it.peaks.maxOrNull()?:0}?:1)
        }
        Canvas(Modifier.fillMaxWidth().height(146.dp).scrub(false)){
            val at=motion.value.toLong().coerceIn(0,duration)
            val first=windowStart(at,duration)
            val step=size.width*barWidth/span
            val stroke=minOf(step*.60f,3.dp.toPx())
            val mid=size.height*.55f
            val x0=(at-first)*size.width/span
            clipRect {
                var ms=first/barWidth*barWidth
                while(ms<first+span){
                    val x=(ms-first+barWidth*.5f)*size.width/span
                    val peak=if(pending)previewData?.let{
                        if(ms<it.start)0 else it.peaks.getOrNull(((ms-it.start)/100).toInt())?:0
                    }?:0 else t.peakAt(ms,barWidth)
                    val amp=(peak.toFloat()/heightScale).coerceIn(0f,1f).pow(.70f)
                    val r=maxOf(.65.dp.toPx(),amp*size.height*.38f)
                    drawLine(if(x<x0)accent else future,Offset(x,mid-r),Offset(x,mid+r),stroke,StrokeCap.Round)
                    ms+=barWidth
                }
                var tick=first/200*200
                while(tick<=first+span){
                    val x=(tick-first)*size.width/span
                    drawLine(if(tick%1000==0L)future else faint,Offset(x,0f),
                        Offset(x,if(tick%1000==0L)8.dp.toPx() else 3.dp.toPx()),1.dp.toPx())
                    tick+=200
                }
            }
            drawLine(accent,Offset(x0,12.dp.toPx()),Offset(x0,size.height),1.6.dp.toPx(),StrokeCap.Round)
            drawCircle(accent,3.dp.toPx(),Offset(x0,12.dp.toPx()))
        }
        BoxWithConstraints(Modifier.fillMaxWidth().height(42.dp)){
            Canvas(Modifier.fillMaxSize().scrub(true)){
                val x=size.width*pos/duration
                drawLine(faint,Offset(0f,center.y),Offset(size.width,center.y),2.dp.toPx(),StrokeCap.Round)
                drawLine(accent,Offset(0f,center.y),Offset(x,center.y),2.dp.toPx(),StrokeCap.Round)
                drawCircle(accent,5.dp.toPx(),Offset(x,center.y))
            }
            val w=maxWidth
            for((at,added) in t.markers){
                Box(Modifier.offset(x=w*(at.toFloat()/duration)-14.dp).width(28.dp).fillMaxHeight()
                    .clickable{m.seek(at)}.semantics{contentDescription="Jump to extension from "+stamp(added)},
                    Alignment.TopCenter){Box(Modifier.size(7.dp).background(accent,CircleShape))}
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){
            Small(clock(pos),color=ink)
            val skipped=t.entry.duration-duration
            if(m.preparingSpeech || loading){
                Row(Modifier.weight(1f),horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically){
                    CircularProgressIndicator(Modifier.size(13.dp),color=accent,strokeWidth=1.5.dp)
                    Spacer(Modifier.width(6.dp))
                    Small(when{
                        m.buffering->"Finding more speech…"
                        m.preparingSpeech->"Scanning "+(m.scannedMs*100/maxOf(1L,m.current?.duration?:1L)).coerceAtMost(99)+"%"
                        else->"Loading waveform"
                    },size=12)
                }
            } else Small(when {
                pending && unavailable->"Waveform unavailable"
                pending->""
                t.entry.clips.any{it.analysisFailed}->"Speech detection unavailable"
                t.entry.clips.all{it.speech.isEmpty()}->"No speech detected"
                !t.filtered->""
                skipped<100->"No pauses to skip"
                skipped>=60000->clock(skipped)+" skipped"
                else->"%.1fs skipped".format(Locale.US,skipped/1000f)
            },Modifier.weight(1f),size=12)
            Small(clock(duration+500),color=ink)
        }
    }
}

internal class SpeedArcState {
    var open by mutableStateOf(false)
    var origin by mutableStateOf(Offset.Zero)
    var anchor by mutableStateOf(Offset.Zero)
}

internal fun rateIndex(start:Int,dy:Float,step:Float)=
    (start+(dy/step).roundToInt()).coerceIn(0,speeds.lastIndex)

@Composable internal fun SpeedButton(m:JournalModel,arc:SpeedArcState){
    val view=LocalView.current
    val accent=rust
    Row(Modifier.width(81.dp).height(48.dp)
        .onGloballyPositioned{arc.anchor=it.positionInRoot()+Offset(it.size.width/2f,it.size.height/2f)}
        .clip(CircleShape).border(1.dp,if(arc.open)accent else outline,CircleShape)
        .semantics(mergeDescendants=true){
            contentDescription="Playback speed"
            stateDescription=speed(m.rate)
            progressBarRangeInfo=ProgressBarRangeInfo(m.rate,.5f..2f,5)
            onClick("Choose speed"){arc.open=true;true}
            onLongClick("Slide up to slow down or down to speed up"){arc.open=true;true}
            setProgress { requested->m.changeSpeed(speeds.minBy{abs(it-requested)});true }
        }
        .pointerInput(m){
            awaitEachGesture {
                val down=awaitFirstDown()
                val start=speeds.indexOf(m.rate)
                val step=36.dp.toPx()
                down.consume()
                // A short tap exposes the same stops for one-handed selection.
                val released=withTimeoutOrNull(270L) {
                    val up=waitForUpOrCancellation()
                    if(up!=null){up.consume();arc.open=true}
                    true
                }
                if(released==true)return@awaitEachGesture
                arc.open=true
                view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                try{
                    while(true){
                        val event=awaitPointerEvent()
                        val change=event.changes.firstOrNull{it.id==down.id}?:break
                        if(change.isConsumed)break
                        val index=rateIndex(start,change.position.y-down.position.y,step)
                        if(speeds[index]!=m.rate){
                            m.changeSpeed(speeds[index])
                            view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                        }
                        change.consume()
                        if(!change.pressed)break
                    }
                }finally{arc.open=false}
            }
        },verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){
        Text(speed(m.rate),fontSize=14.sp,fontWeight=FontWeight.Medium)
        Spacer(Modifier.width(5.dp))
        Symbol(R.drawable.ic_chevron,size=15)
    }
}

@Composable internal fun SpeedArc(m:JournalModel,arc:SpeedArcState){
    val accent=rust
    val faint=outline
    val labels=grey
    val bg=paper
    val active=speeds.indexOf(m.rate)
    BoxWithConstraints(Modifier.fillMaxSize().background(bg.copy(alpha=.48f))
        .pointerInput(Unit){detectTapGestures{arc.open=false}}
        .semantics{contentDescription="Speed arc"}){
        val radius=minOf(116.dp,(maxHeight*.5f-57.dp).coerceAtLeast(58.dp),maxWidth*.32f)
        val centerX=with(androidx.compose.ui.platform.LocalDensity.current){(arc.anchor.x-arc.origin.x).toDp()}.coerceIn(maxWidth*.62f,maxWidth-38.dp)
        val limit=minOf(radius+50.dp,maxHeight*.5f)
        val centerY=with(androidx.compose.ui.platform.LocalDensity.current){(arc.anchor.y-arc.origin.y).toDp()}.coerceIn(limit,maxHeight-limit)
        Canvas(Modifier.fillMaxSize()){
            val c=Offset(centerX.toPx(),centerY.toPx())
            val r=radius.toPx()
            drawRect(Brush.radialGradient(0f to bg,.65f to bg,.78f to bg.copy(alpha=.96f),
                1f to bg.copy(alpha=0f),center=c,radius=r+126.dp.toPx()))
            val rect=c-Offset(r,r)
            drawArc(faint,90f,180f,false,rect,Size(r*2,r*2),style=Stroke(1.dp.toPx()))
            for(i in 0..36){
                val a=Math.toRadians(270.0-5.0*i)
                val unit=Offset(cos(a).toFloat(),sin(a).toFloat())
                val major=i%6==0
                val sel=i==active*6
                drawLine(if(sel)accent else if(major)labels else faint,
                    c+unit*(r-5.dp.toPx()),c+unit*(r-(if(major)17 else 10).dp.toPx()),
                    if(major)2.dp.toPx() else 1.dp.toPx(),StrokeCap.Round)
                if(sel)drawCircle(accent,5.dp.toPx(),c+unit*r)
            }
        }
        for((index,value) in speeds.withIndex()){
            val a=Math.toRadians(270.0-30.0*index)
            val distance=radius+29.dp
            val x=centerX+distance*cos(a).toFloat()
            val y=centerY+distance*sin(a).toFloat()
            val chosen=index==active
            Box(Modifier.offset(x-29.dp,y-23.dp).width(58.dp).height(46.dp)
                .clip(CircleShape).clickable{m.changeSpeed(value);arc.open=false}
                .semantics{selected=chosen},Alignment.Center){
                Text(speed(value),fontSize=if(chosen)17.sp else 14.sp,color=if(chosen)accent else labels,
                    fontWeight=if(chosen)FontWeight.SemiBold else FontWeight.Medium,fontFamily=sans)
            }
        }
        Column(Modifier.offset(centerX-83.dp,centerY-38.dp).width(116.dp),horizontalAlignment=Alignment.CenterHorizontally){
            Text(speed(m.rate),fontFamily=serif,fontWeight=FontWeight.Medium,fontSize=34.sp,color=ink)
            Small(if(m.rate==1f)"Normal" else if(m.rate<1f)"Slower" else "Faster",size=12)
        }
    }
}
