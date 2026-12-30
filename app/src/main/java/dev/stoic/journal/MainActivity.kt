package dev.stoic.journal

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.view.WindowCompat
import androidx.compose.foundation.selection.toggleable
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.*

internal val serif=FontFamily(Font(R.font.stoic_serif,FontWeight.Medium))
internal val sans=FontFamily(Font(R.font.journal),Font(R.font.journal_medium,FontWeight.Medium),Font(R.font.journal_semibold,FontWeight.SemiBold))
private val medium=FontWeight.Medium
private val semibold=FontWeight.SemiBold
private val dateTime=DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm:ss a", Locale.US)
private val shortTime=DateTimeFormatter.ofPattern("h:mm a", Locale.US)
private fun local(ms:Long)=Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
private fun time(ms:Long)=shortTime.format(local(ms))
internal fun stamp(ms:Long)=dateTime.format(local(ms))
internal fun clock(ms:Long):String {
    val n=ms.coerceAtLeast(0)/1000
    return (if(n>=3600)"${n/3600}:" else "")+"%02d:%02d".format(Locale.US,n/60%60,n%60)
}
internal fun speed(f:Float)=f.toString().removeSuffix(".0")+"×"

class MainActivity:ComponentActivity() {
    private val model by viewModels<JournalModel>()
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Allow Android Studio device mirroring in test builds.
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        setContent {
            val dark=model.darkOverride ?: isSystemInDarkTheme()
            SideEffect {
                WindowCompat.getInsetsController(window,window.decorView).apply {
                    isAppearanceLightStatusBars=!dark
                    isAppearanceLightNavigationBars=!dark
                }
            }
            MaterialTheme(colorScheme=if(dark)nightPalette else lightPalette) {
                CompositionLocalProvider(LocalTextStyle provides TextStyle(fontFamily=sans,color=ink,fontSize=15.sp)) {
                    Stoic(model, this@MainActivity)
                }
            }
        }
    }
    override fun onDestroy(){model.cancelPrompt();super.onDestroy()}
    override fun onStart(){super.onStart();model.onStart()}
    override fun onStop(){if(!isChangingConfigurations)model.onStop();super.onStop()}
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun Stoic(m:JournalModel, activity:MainActivity){
    val context=LocalContext.current
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){m.selected(it)}
    val chooseFiles:()->Unit={m.sheet=null;picker.launch(arrayOf("audio/*","application/ogg","video/mp4"))}
    val view=LocalView.current
    val duringImport=m.importing.isNotEmpty()
    DisposableEffect(duringImport){
        if(duringImport)view.keepScreenOn=true
        onDispose { if(duringImport)view.keepScreenOn=false }
    }
    var target by remember { mutableStateOf<Entry?>(null) }
    val request=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()){
        if(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
            m.startRecord(target)
        else m.message("Allow microphone access in Android settings to record.")
        target=null
    }
    val record:(Entry?)->Unit={ entry ->
        val permissions=mutableListOf<String>()
        if(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)
            permissions.add(Manifest.permission.RECORD_AUDIO)
        if(android.os.Build.VERSION.SDK_INT>=33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){
            val prefs=context.getSharedPreferences("permissions",0)
            if(!prefs.getBoolean("askedNotifications",false)){
                prefs.edit().putBoolean("askedNotifications",true).apply()
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if(permissions.isEmpty())m.startRecord(entry)
        else {target=entry;request.launch(permissions.toTypedArray())}
    }
    BackHandler(m.busy||m.searching||m.page !in listOf(Page.LOCK,Page.JOURNAL)){m.back()}
    Box(Modifier.fillMaxSize().background(paper).safeDrawingPadding().imePadding()) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().weight(1f)){
                when(m.page){
                    Page.LOCK->Password(m,activity)
                    Page.JOURNAL->Library(m)
                    Page.ASK->Ask()
                    Page.RECORD->Recording(m)
                    Page.PLAYER->Player(m,record)
                }
            }
            if(m.page==Page.JOURNAL||m.page==Page.ASK) Bottom(m,record)
        }
        if(m.preparingSpeech && m.timeline?.filtered!=true) {
            Box(Modifier.fillMaxSize().background(paper.copy(alpha=.97f)).clickable{},Alignment.Center){
                Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(16.dp)){
                    CircularProgressIndicator(Modifier.size(34.dp),color=red,strokeWidth=2.dp)
                    Title("Finding speech",26)
                    Small("Scanned "+clock(m.scannedMs)+" of "+clock(m.current?.duration?:0L))
                    TextButton({m.selectAudio(false)}) {Text("Use original",color=rust,fontFamily=sans)}
                }
            }
        } else if(m.busy&&!m.preparingSpeech&&m.page!=Page.LOCK) {
            Box(Modifier.fillMaxSize().background(paper.copy(alpha=.88f)).clickable(enabled=true){},Alignment.Center){
                Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(14.dp)){
                    CircularProgressIndicator(Modifier.size(26.dp),color=red,strokeWidth=2.dp)
                    Text(if(duringImport)m.importing else if(m.page==Page.RECORD)"Saving and finding speech…" else "Saving…",fontFamily=sans)
                    if(duringImport){
                        Small("Keep Stoic open while importing.")
                        TextButton(onClick={m.stopImport=true},enabled=!m.stopImport) {
                            Text(if(m.stopImport)"Stopping after this file…" else "Stop after this file",color=rust,fontFamily=sans)
                        }
                    }
                }
            }
        }
    }
    val panel=m.sheet
    if(panel!=null){
        ModalBottomSheet(onDismissRequest={if(!m.busy)m.sheet=null},
            sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),
            containerColor=paper,contentColor=ink,tonalElevation=0.dp){
            Panel(m,panel,record,chooseFiles,activity)
        }
    }
}

@Composable private fun Title(str:String,size:Int=32,modifier:Modifier=Modifier){
    Text(str,modifier,fontFamily=serif,fontWeight=medium,color=ink,fontSize=size.sp,
        letterSpacing=(-size*.044).sp,lineHeight=(size*1.24).sp,textAlign=TextAlign.Center,maxLines=3,overflow=TextOverflow.Ellipsis)
}
@Composable internal fun Symbol(res:Int,label:String?=null,size:Int=23,color:Color=ink){
    Icon(painterResource(res),label,Modifier.size(size.dp),tint=color)
}
@Composable private fun TapIcon(res:Int,label:String,color:Color=ink,size:Int=23,click:()->Unit){
    IconButton(onClick=click){ Symbol(res,label,size,color) }
}
@Composable private fun Round(res:Int,label:String,primary:Boolean=false,size:Int=46,icon:Int=20,click:()->Unit){
    Box(Modifier.size(size.dp).clip(CircleShape).then(
        if(primary)Modifier.background(Color(0xFFD7532C)) else Modifier.border(1.dp,outline,CircleShape)
    ).clickable(role=Role.Button,onClick=click),Alignment.Center){
        Symbol(res,label,icon,if(primary)Color.White else ink)
    }
}
@Composable private fun Landscape(modifier:Modifier) {
    Image(painterResource(R.drawable.ink),null,modifier.fillMaxWidth(),contentScale=ContentScale.Crop,
        colorFilter=if(night)nightInk else ColorFilter.tint(paper,BlendMode.Modulate))
}
@Composable internal fun Small(str:String,modifier:Modifier=Modifier,color:Color=grey,size:Int=13) {
    Text(str,modifier,fontFamily=sans,fontSize=size.sp,lineHeight=(size+6).sp,color=color,textAlign=TextAlign.Center)
}
@Composable private fun Field(value:String,hint:String,password:Boolean=false,modifier:Modifier=Modifier,
                              submit:(()->Unit)?=null,onChange:(String)->Unit){
    var reveal by remember {mutableStateOf(false)}
    Row(modifier.heightIn(min=55.dp),verticalAlignment=Alignment.CenterVertically){
        BasicTextField(value,onChange,Modifier.weight(1f).semantics{contentDescription=hint}.padding(vertical=14.dp),
            textStyle=TextStyle(fontFamily=sans,fontSize=16.sp,color=ink),singleLine=true,cursorBrush=SolidColor(red),
            visualTransformation=if(password&&!reveal)PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions=KeyboardOptions(keyboardType=if(password)KeyboardType.Password else KeyboardType.Text,
                imeAction=if(submit!=null)ImeAction.Done else ImeAction.Next),
            keyboardActions=KeyboardActions(onDone={ submit?.invoke() }),
            decorationBox={inner->Box{if(value.isEmpty())Small(hint,size=15);inner()}})
        if(password) TapIcon(if(reveal)R.drawable.ic_blind else R.drawable.ic_eye,
            if(reveal)"Hide password" else "Show password",grey,21){reveal=!reveal}
    }
    HorizontalDivider(color=outline)
}
@Composable private fun Password(m:JournalModel,activity:MainActivity){
    var pw by remember {mutableStateOf("")}
    var confirm by remember {mutableStateOf("")}
    val setup=m.setup
    val submit:()->Unit={
        m.error=when {
            pw.isEmpty()->"Enter your password."
            setup&&pw.length<8->"Use at least 8 characters."
            setup&&pw!=confirm->"Passwords don’t match."
            else->""
        }
        if(m.error.isEmpty()&&!m.busy)m.unlock(pw)
    }
    BoxWithConstraints(Modifier.fillMaxSize()){
        val compact=maxHeight<685.dp
        val artHeight=(maxHeight*.25f).coerceIn(92.dp,215.dp)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min=maxHeight).padding(vertical=22.dp),
            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
            Title("Stoic",if(compact)46 else 59)
            Spacer(Modifier.height(if(compact)10.dp else 22.dp))
            Landscape(Modifier.height(artHeight))
            Spacer(Modifier.height(if(compact)16.dp else 38.dp))
            Column(Modifier.widthIn(max=430.dp).fillMaxWidth().padding(horizontal=32.dp),horizontalAlignment=Alignment.CenterHorizontally){
                Title(if(setup)"Protect your journal" else "Welcome back",27)
                if(m.recorder!=null && !m.paused)Small("Recording in progress",color=rust)
                Spacer(Modifier.height(14.dp))
                Field(pw,if(setup)"New password" else "Password",true,submit=if(setup)null else submit){pw=it;m.error=""}
                if(setup)Field(confirm,"Confirm password",true,submit=submit){confirm=it;m.error=""}
                Box(Modifier.heightIn(min=34.dp),Alignment.Center){Small(m.error,color=rust,size=12)}
                Button(submit,Modifier.fillMaxWidth().height(54.dp),enabled=!m.busy,
                    colors=ButtonDefaults.buttonColors(containerColor=Color(0xFFC64B26))) {
                    Symbol(R.drawable.ic_lock,null,19,Color.White)
                    Spacer(Modifier.width(10.dp))
                    Text(if(m.busy)"Please wait…" else if(setup)"Create password" else "Unlock journal",color=Color.White,fontFamily=sans,fontWeight=semibold,fontSize=15.sp)
                }
                if(!setup && m.fingerprint){
                    Spacer(Modifier.height(10.dp))
                    TextButton({m.biometric(activity,false)},enabled=!m.busy) {
                        Symbol(R.drawable.ic_fingerprint,size=25,color=rust)
                        Spacer(Modifier.width(9.dp))
                        Text("Use fingerprint",fontFamily=sans,fontWeight=medium,color=rust,fontSize=15.sp)
                    }
                }
                Spacer(Modifier.height(17.dp))
                Small(if(setup)"Choose at least 8 characters. If you forget your password, your entries can’t be recovered." else "Your entries are encrypted on this phone.",Modifier.widthIn(max=310.dp))
            }
        }
    }
}
@Composable private fun Bottom(m:JournalModel,record:(Entry?)->Unit){
    Box(Modifier.fillMaxWidth().height(100.dp)){
        HorizontalDivider(Modifier.padding(top=11.dp),color=line)
        Row(Modifier.fillMaxSize().padding(horizontal=13.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceEvenly){
            @Composable fun Tab(label:String,res:Int,selected:Boolean,action:()->Unit){
                Column(Modifier.width(86.dp).clip(CircleShape).clickable(onClick=action).padding(vertical=12.dp),
                    horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(5.dp)){
                    val tint=if(selected)ink else grey
                    Symbol(res,null,24,tint)
                    Text(label,fontSize=12.sp,fontWeight=if(selected)semibold else medium,color=tint)
                }
            }
            Tab("Journal",R.drawable.ic_book,m.page==Page.JOURNAL){m.home();m.query="";m.searching=false}
            Box(Modifier.offset(y=(-5).dp).size(88.dp).background(paper,CircleShape).border(1.dp,red.copy(alpha=.23f),CircleShape),Alignment.Center){
                Round(R.drawable.ic_mic,"Record new entry",true,74,31){record(null)}
            }
            Tab("Ask AI",R.drawable.ic_ai,m.page==Page.ASK){m.page=Page.ASK;m.searching=false;m.query=""}
        }
    }
}

@Composable private fun Library(m:JournalModel) {
    val groups=remember(m.entries,m.query){
        m.entries.filter {it.title.contains(m.query.trim(),ignoreCase=true)}
            .sortedByDescending{it.added}.groupBy {local(it.added).toLocalDate()}
    }
    Column(Modifier.fillMaxSize()){
        if(m.searching){
            val focus=remember{FocusRequester()}
            Row(Modifier.padding(end=16.dp),verticalAlignment=Alignment.CenterVertically){
                TapIcon(R.drawable.ic_back,"Close search"){m.back()}
                Column(Modifier.weight(1f)){Field(m.query,"Search entries",modifier=Modifier.focusRequester(focus),submit={}){m.query=it}}
                TapIcon(R.drawable.ic_close,"Clear"){m.query=""}
            }
            LaunchedEffect(Unit){focus.requestFocus()}
        }
        LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(bottom=20.dp)){
            if(!m.searching)item {
                Row(Modifier.fillMaxWidth().height(72.dp).padding(start=25.dp,end=13.dp),verticalAlignment=Alignment.CenterVertically) {
                    Title("Stoic",43)
                    Spacer(Modifier.weight(1f))
                    TapIcon(R.drawable.ic_lock,"Lock journal",size=20){m.lock()}
                    TapIcon(R.drawable.ic_search,"Search journal"){m.searching=true}
                    TapIcon(R.drawable.ic_more,"Journal settings"){m.sheet=Sheet.SETTINGS}
                }
                Landscape(Modifier.aspectRatio(2.55f))
            }
            if(groups.isEmpty())item {
                Column(Modifier.fillMaxWidth().padding(top=65.dp,start=20.dp,end=20.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                    Title(if(m.searching)"No matches" else "Your journal is empty",26)
                    Spacer(Modifier.height(10.dp))
                    Small(if(m.searching)"Try a different title." else "Tap the microphone to record your first entry.",size=14)
                }
            }
            for((day,rows) in groups){
                item{
                    val label=when(day){
                        LocalDate.now()->"Today"
                        LocalDate.now().minusDays(1)->"Yesterday"
                        else->day.format(DateTimeFormatter.ofPattern("MMM d, yyyy",Locale.US))
                    }
                    Text(label.uppercase(Locale.US),Modifier.padding(start=25.dp,top=24.dp,bottom=5.dp),fontSize=11.sp,
                        fontWeight=semibold,color=grey,letterSpacing=1.9.sp)
                }
                items(rows,key={it.id}){e->
                    Row(Modifier.fillMaxWidth().heightIn(min=87.dp).clickable{m.openEntry(e)}.padding(start=23.dp,end=8.dp),verticalAlignment=Alignment.CenterVertically){
                        Round(R.drawable.ic_play,"Play "+e.title,icon=17){m.openEntry(e,true)}
                        Spacer(Modifier.width(13.dp))
                        Column(Modifier.weight(1f).padding(end=8.dp)){
                            Text(e.title,fontSize=16.sp,fontWeight=medium,letterSpacing=(-.35).sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                            Spacer(Modifier.height(6.dp))
                            Small(time(e.added)+"   ·   "+clock(e.duration+500),size=12)
                        }
                        TapIcon(R.drawable.ic_more,"Options for "+e.title,grey,20){m.options(e)}
                    }
                    if(rows.last().id!=e.id)HorizontalDivider(Modifier.padding(horizontal=24.dp),color=line)
                }
            }
        }
    }
}

@Composable private fun Header(label:String,m:JournalModel,controls:Boolean){
    Box(Modifier.fillMaxWidth().height(62.dp).padding(horizontal=11.dp),contentAlignment=Alignment.Center){
        if(controls)Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            TapIcon(R.drawable.ic_back,"Back to journal"){m.home()}
            TapIcon(R.drawable.ic_more,"Entry options"){m.options(m.current!!)}
        }
        Text(label,fontWeight=medium)
    }
}
@Composable private fun Player(m:JournalModel,record:(Entry?)->Unit) {
    val entry=m.current?:return
    val t=m.timeline?:return
    Column {
        Header("Entry",m,true)
        val arc=remember{SpeedArcState()}
        BackHandler(arc.open){arc.open=false}
        BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned{arc.origin=it.positionInRoot()}){
            val h=maxHeight
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=h)
                .padding(vertical=14.dp),horizontalAlignment=Alignment.CenterHorizontally,
                verticalArrangement=Arrangement.SpaceEvenly){
                Column(horizontalAlignment=Alignment.CenterHorizontally,modifier=Modifier.padding(horizontal=22.dp,vertical=12.dp)){
                    Title(entry.title,33)
                }
                SeekWave(m,t)
                Row(Modifier.widthIn(max=370.dp).padding(horizontal=20.dp,vertical=13.dp),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically){
                    Row(Modifier.weight(1f).background(inset,CircleShape).padding(3.dp)) {
                        for(active in listOf(true,false)){
                            val selected=active==t.filtered
                            Box(Modifier.weight(1f).height(41.dp).clip(CircleShape).background(if(selected)paper else Color.Transparent)
                                .clickable{m.selectAudio(active)}.semantics{this.selected=selected},Alignment.Center) {
                                Text(if(active)"Speech only" else "Original",color=if(selected)ink else grey,
                                    fontWeight=if(selected)semibold else medium,fontSize=13.sp,letterSpacing=(-.2).sp)
                            }
                        }
                    }
                    SpeedButton(m,arc)
                }
                Row(Modifier.fillMaxWidth().padding(vertical=12.dp),horizontalArrangement=Arrangement.SpaceEvenly,verticalAlignment=Alignment.CenterVertically){
                    @Composable fun Skip(forward:Boolean){
                        Box(Modifier.size(50.dp).clip(CircleShape).clickable {m.seek(m.position+if(forward)10000 else -10000)},Alignment.Center){
                            Symbol(if(forward)R.drawable.ic_next else R.drawable.ic_prev,if(forward)"Forward ten seconds" else "Back ten seconds",29)
                            Text("10",fontSize=11.sp,fontWeight=semibold)
                        }
                    }
                    Skip(false)
                    Round(if(m.playing)R.drawable.ic_pause else R.drawable.ic_play,if(m.playing)"Pause" else "Play",true,76,30){
                        if(m.playing)m.pausePlayback() else m.startPlayback()
                    }
                    Skip(true)
                }
                OutlinedButton({record(entry)},Modifier.padding(vertical=13.dp).height(53.dp),border=BorderStroke(1.dp,outline)) {
                    Symbol(R.drawable.ic_extend,color=red)
                    Spacer(Modifier.width(10.dp))
                    Text("Extend recording",color=ink,fontFamily=sans,fontSize=15.sp)
                }
            }
            if(arc.open)SpeedArc(m,arc)
        }
    }
}

@Composable private fun SpectrumView(frames:List<FloatArray>,modifier:Modifier){
    val accent=red
    val faint=outline
    val shades=if(night)listOf(paper,Color(0xFF472E27),Color(0xFF994325),red,Color(0xFFFFBC81),ink)
        else listOf(paper,Color(0xFFFAE7CE),Color(0xFFF4B179),red,Color(0xFF803018),ink)
    val tones=remember(shades) {
        Array(256){n->
            val x=minOf(4.999f,n/51f)
            lerp(shades[x.toInt()],shades[x.toInt()+1],x-x.toInt())
        }
    }
    Canvas(modifier) {
        // One time scale, two equal-height lanes. Pair adjacent FFT frames to
        // slow the visual sweep and keep the waveform strokes easy to follow.
        val gap=18.dp.toPx()
        val lane=(size.height-gap)*.5f
        val width=size.width/120f
        val band=lane/64f
        val middle=lane*1.5f+gap
        for(i in 0 until 120){
            val end=frames.lastIndex-i*2
            val a=frames.getOrNull(end)
            val b=frames.getOrNull(end-1)
            val left=size.width-(i+1)*width
            if(a!=null)for(y in 0 until 64){
                val v=maxOf(a[y],b?.get(y)?:0f)
                if(v>.02f)drawRect(tones[(255*v).toInt().coerceIn(0,255)],
                    Offset(left,(63-y)*band),Size(width+.5f,band+.5f))
            }
            val amplitude=maxOf(a?.getOrNull(64)?:0f,b?.getOrNull(64)?:0f)
            val r=maxOf(.8.dp.toPx(),(amplitude*1.6f).coerceAtMost(1f)*lane*.48f)
            val x=left+width/2
            drawLine(if(a==null)faint else accent,Offset(x,middle-r),Offset(x,middle+r),
                width*.63f,StrokeCap.Round)
        }
    }
}
@Composable private fun Recording(m:JournalModel) {
    val rec=m.recorder?:return
    val old=m.current
    Column {
        Header(if(old==null)"New entry" else "Extend recording",m,false)
        BoxWithConstraints(Modifier.fillMaxSize()){
            val h=maxHeight
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=h).padding(vertical=18.dp),
                horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.SpaceEvenly){
                Column(horizontalAlignment=Alignment.CenterHorizontally){
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)){
                        Box(Modifier.size(8.dp).background(if(m.paused)grey else red,CircleShape))
                        Text(if(m.paused)"PAUSED" else "RECORDING",fontSize=11.sp,fontWeight=semibold,color=grey,letterSpacing=1.8.sp)
                    }
                    Text(clock(m.recorded),fontSize=60.sp,letterSpacing=(-3.4).sp,modifier=Modifier.padding(vertical=8.dp))
                    Text(if(old!=null)old.title+" · "+clock(old.duration)+" original" else stamp(rec.added),
                        Modifier.padding(horizontal=26.dp),fontSize=13.sp,color=grey,maxLines=1,overflow=TextOverflow.Ellipsis)
                }
                SpectrumView(m.graph,Modifier.fillMaxWidth().height((h*.50f).coerceIn(224.dp,465.dp)))
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceEvenly){
                    @Composable fun Control(label:String,res:Int,main:Boolean=false,click:()->Unit){
                        Column(Modifier.width(86.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(10.dp)){
                            Round(res,label,main,if(main)76 else 54,if(main)31 else 23,click)
                            Text(label,Modifier.clickable(onClick=click),fontSize=13.sp,fontWeight=medium)
                        }
                    }
                    Control("Discard",R.drawable.ic_trash){m.pauseRecord();m.sheet=Sheet.DISCARD}
                    if(!rec.closed)Control(if(m.paused)"Resume" else "Pause",if(m.paused)R.drawable.ic_play else R.drawable.ic_pause,true){
                        if(m.paused)m.resumeRecord() else m.pauseRecord()
                    }
                    Control("Save",R.drawable.ic_check){m.requestSave()}
                }
            }
        }
    }
}
@Composable private fun Ask(){
    var question by remember{mutableStateOf("")}
    var sent by remember{mutableStateOf("")}
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=25.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().height(75.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
            Title("Ask AI",42)
            Text("V2 PREVIEW",letterSpacing=1.6.sp,fontSize=11.sp,fontWeight=semibold,color=grey)
        }
        Spacer(Modifier.height(75.dp))
        Symbol(R.drawable.ic_ai,size=42,color=red)
        Spacer(Modifier.height(18.dp))
        Title(sent.ifEmpty{"Ask your journal"})
        Spacer(Modifier.height(15.dp))
        Small(if(sent.isEmpty())"Explore your recordings with a question." else "This is a preview. Answers will link to moments in your recordings in V2.",size=14)
        Spacer(Modifier.height(26.dp))
        for(s in listOf("What have I said about discipline?","What kept coming up this week?")){
            OutlinedButton({question=s;sent=""},border=BorderStroke(1.dp,outline)){Small(s,color=ink)}
            Spacer(Modifier.height(8.dp))
        }
        Spacer(Modifier.height(54.dp))
        Row(Modifier.border(1.dp,outline,CircleShape).padding(start=17.dp,end=4.dp,top=4.dp,bottom=4.dp),verticalAlignment=Alignment.CenterVertically) {
            BasicTextField(question,{question=it.take(400)},Modifier.weight(1f),textStyle=TextStyle(color=ink,fontFamily=sans,fontSize=15.sp),
                maxLines=3,decorationBox={inner->Box{if(question.isEmpty())Small("Ask a question…",size=15);inner()}})
            Box(Modifier.size(42.dp).background(if(question.isBlank())grey else ink,CircleShape).clip(CircleShape)
                .clickable(enabled=question.isNotBlank()){sent=question;question=""},Alignment.Center){Symbol(R.drawable.ic_up,"Preview question",22,paper)}
        }
    }
}
@Composable private fun Panel(m:JournalModel,panel:Sheet,record:(Entry?)->Unit,chooseFiles:()->Unit,activity:MainActivity){
    val entry=m.current
    val new=m.page==Page.RECORD
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start=25.dp,end=25.dp,bottom=30.dp)){
        Title(when(panel){
            Sheet.SETTINGS->"Journal settings"
            Sheet.ENABLE->"Enable fingerprint unlock?"
            Sheet.DISABLE->"Turn off fingerprint unlock?"
            Sheet.IMPORT->if(m.chosen.size==1)"Import 1 recording?" else "Import ${m.chosen.size} recordings?"
            Sheet.RESULT->"Import summary"
            Sheet.MENU->entry?.title.orEmpty()
            Sheet.NAME->if(new)"Save entry" else "Rename entry"
            Sheet.DISCARD->if(entry==null)"Discard recording?" else "Discard extension?"
            Sheet.DELETE->"Delete entry?"
        },26)
        Spacer(Modifier.height(18.dp))
        @Composable fun Option(str:String,icon:Int?=null,danger:Boolean=false,selected:Boolean=false,click:()->Unit){
            val color=if(danger||selected)rust else ink
            HorizontalDivider(color=line)
            Row(Modifier.fillMaxWidth().height(53.dp).clickable(onClick=click),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(15.dp)){
                if(icon!=null)Symbol(icon,size=21,color=color)
                Text(str,Modifier.weight(1f),fontFamily=sans,color=color,fontSize=16.sp)
                if(selected)Symbol(R.drawable.ic_check,color=rust)
            }
        }
        @Composable fun Actions(label:String,enabled:Boolean=true,danger:Boolean=false,confirm:()->Unit){
            Row(Modifier.fillMaxWidth().padding(top=20.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)){
                Button({m.sheet=null},Modifier.weight(1f).height(51.dp),colors=ButtonDefaults.buttonColors(containerColor=inset,contentColor=ink)){Text("Cancel",fontFamily=sans)}
                Button(confirm,Modifier.weight(1f).height(51.dp),enabled=enabled,colors=ButtonDefaults.buttonColors(containerColor=if(danger)rust else ink)){Text(label,fontFamily=sans,color=paper)}
            }
        }
        when(panel){
            Sheet.SETTINGS->{
                Option(if(m.fingerprint)"Turn off fingerprint unlock" else "Enable fingerprint unlock",R.drawable.ic_fingerprint){
                    m.sheet=if(m.fingerprint)Sheet.DISABLE else Sheet.ENABLE
                }
                HorizontalDivider(color=line)
                val dark=night
                Row(Modifier.fillMaxWidth().heightIn(min=58.dp).toggleable(dark,role=Role.Switch,onValueChange=m::setDark),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(15.dp)){
                    Symbol(R.drawable.ic_theme,size=21)
                    Text("Dark mode",Modifier.weight(1f),fontFamily=sans,color=ink,fontSize=16.sp)
                    Switch(checked=dark,onCheckedChange=null,colors=SwitchDefaults.colors(
                        checkedTrackColor=rust,checkedThumbColor=paper,uncheckedTrackColor=inset,
                        uncheckedThumbColor=grey,uncheckedBorderColor=outline))
                }
                Option("Import audio files",R.drawable.ic_import){chooseFiles()}
                Option("Close",R.drawable.ic_close){m.sheet=null}
            }
            Sheet.ENABLE->{
                Small("Anyone with a strong biometric enrolled on this phone can unlock Stoic. Keep your password in case your fingerprints change.",size=14)
                Actions("Enable"){m.biometric(activity,true)}
            }
            Sheet.DISABLE->{
                Small("You’ll need your journal password to unlock Stoic.",size=14)
                Actions("Turn off"){m.disableFingerprint()}
            }
            Sheet.IMPORT->{
                Small("Stoic will make encrypted journal entries and skip duplicates. Your original files stay where they are.",size=14)
                Spacer(Modifier.height(12.dp))
                Small("Keep Stoic open. M4A recordings stay compressed. Speech detection runs when you choose Speech only or save an extension.")
                Actions("Import",m.chosen.isNotEmpty()&&!m.busy){m.importSelected()}
            }
            Sheet.RESULT->{
                Small(m.report,size=15)
                if(m.failedNames.isNotEmpty()){
                    Spacer(Modifier.height(16.dp))
                    Small("These files couldn’t be imported. Check storage and try again.",size=14)
                    m.failedNames.forEach {Small(it,Modifier.padding(top=6.dp))}
                }
                Spacer(Modifier.height(20.dp))
                Option("Done",R.drawable.ic_check){m.sheet=null}
            }
            Sheet.MENU->{
                if(entry!=null) {
                    for((label,at) in listOf("Added on" to entry.added,"Last edited on" to entry.edited)) {
                        Row(Modifier.fillMaxWidth().padding(bottom=6.dp),horizontalArrangement=Arrangement.SpaceBetween) {
                            Small(label,size=12)
                            Small(stamp(at),color=ink,size=12)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
                Option("Extend recording",R.drawable.ic_extend){m.sheet=null;record(entry)}
                Option("Rename",R.drawable.ic_rename){m.sheet=Sheet.NAME}
                Option("Delete",R.drawable.ic_trash,true){m.sheet=Sheet.DELETE}
                Option("Cancel",R.drawable.ic_close){m.sheet=null}
            }
            Sheet.NAME->{
                var title by remember {mutableStateOf(if(new)"" else entry?.title.orEmpty())}
                val fallback=if(new)"Entry at "+time(m.recorder!!.added) else ""
                val value=title.trim().ifEmpty{fallback}
                val save:()->Unit={if(value.isNotEmpty()) {if(new)m.saveRecording(value) else m.rename(value)}}
                val focus=remember { FocusRequester() }
                Field(title,fallback.ifBlank{"Entry title"},modifier=Modifier.focusRequester(focus),submit=save){title=it.take(100)}
                LaunchedEffect(Unit){focus.requestFocus()}
                Actions("Save",value.isNotEmpty()&&!m.busy,confirm=save)
            }
            Sheet.DELETE->{
                Small("“"+entry?.title+"” and all its audio will be permanently deleted.",size=14)
                Actions("Delete",!m.busy,true){m.delete()}
            }
            Sheet.DISCARD->{
                Small(if(entry==null)"This unsaved audio will be lost." else "Your original entry will stay as it was.",size=14)
                Actions("Discard",danger=true){m.discard()}
            }
        }
    }
}
