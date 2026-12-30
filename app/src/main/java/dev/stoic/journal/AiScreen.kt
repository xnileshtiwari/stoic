package dev.stoic.journal

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlin.math.ceil

private enum class AiPanel { SETTINGS, KEY, REMOVE, CHOOSE, CLEAR, CHATS, RENAME, DELETE }

@Composable private fun Heading(label:String, size:Int=27) {
    Text(label, fontFamily=serif, fontWeight=FontWeight.Medium, fontSize=size.sp,
        letterSpacing=(-size*.044).sp, lineHeight=(size*1.25).sp, color=ink, textAlign=TextAlign.Center)
}

@Composable private fun Action(label:String, enabled:Boolean=true, onClick:()->Unit) {
    Button(onClick,Modifier.fillMaxWidth().heightIn(min=51.dp),enabled=enabled,
        colors=ButtonDefaults.buttonColors(containerColor=ink,contentColor=paper)){
        Text(label,fontFamily=sans,fontWeight=FontWeight.SemiBold,fontSize=15.sp,color=if(enabled)paper else grey)
    }
}

@Composable private fun Link(label:String, enabled:Boolean=true, onClick:()->Unit) {
    TextButton(onClick,enabled=enabled) {
        Text(label,color=if(enabled)rust else grey,fontFamily=sans,fontWeight=FontWeight.Medium)
    }
}

private fun recordings(n:Int)=if(n==1)"1 recording" else "$n recordings"
private val AiState.canAsk get()=enabled && keyHint.isNotEmpty() && progress.chunks>0
private val AiState.status get()=when {
    !enabled -> "AI off"
    paused -> "Indexing paused"
    indexing -> "Indexing · ${progress.done} of ${progress.total}"
    progress.chunks==0 -> "No audio indexed"
    else -> recordings(progress.done)+" indexed"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun AiScreen(ai:AiActions,play:(AiHit)->Unit){
    val s=ai.state
    if(!s.ready){
        Box(Modifier.fillMaxSize().padding(25.dp),Alignment.Center){
            if(s.error.isEmpty())CircularProgressIndicator(Modifier.size(24.dp),color=rust,strokeWidth=2.dp)
            else Small(s.error,color=rust,size=15)
        }
        return
    }
    var panel by remember { mutableStateOf<AiPanel?>(null) }
    var editing by remember { mutableStateOf("") }
    val selected=s.threads.find { it.id==s.selected }
    val turns=selected?.turns.orEmpty()
    var draft by remember(s.selected){ mutableStateOf("") }
    var submitted by remember(s.selected){ mutableStateOf("") }
    LaunchedEffect(s.busy,s.error){
        if(!s.busy){
            if(s.error.isNotEmpty() && draft.isBlank())draft=submitted
            submitted=""
        }
    }
    val focus=LocalFocusManager.current
    val setup=when {
        s.keyHint.isBlank() -> AiPanel.KEY
        !s.enabled && s.progress.chunks>0 -> AiPanel.SETTINGS
        s.indexing || s.paused || s.canAsk -> AiPanel.SETTINGS
        else -> AiPanel.CHOOSE
    }
    fun show(p:AiPanel){focus.clearFocus();panel=p}
    Column(Modifier.fillMaxSize()){
        Row(Modifier.fillMaxWidth().heightIn(min=68.dp).padding(start=23.dp,end=10.dp),
            verticalAlignment=Alignment.CenterVertically){
            Heading("Ask AI",36)
            Spacer(Modifier.weight(1f))
            if(s.threads.isNotEmpty())Link("Chats"){show(AiPanel.CHATS)}
            IconButton({show(AiPanel.SETTINGS)}){Symbol(R.drawable.ic_more,"AI settings")}
        }
        if(s.enabled || turns.isNotEmpty()){
            Row(Modifier.fillMaxWidth().clickable{show(setup)}.padding(start=23.dp,end=19.dp,bottom=9.dp,top=4.dp),
                horizontalArrangement=Arrangement.spacedBy(8.dp), verticalAlignment=Alignment.CenterVertically) {
                if(s.indexing)CircularProgressIndicator(Modifier.size(14.dp),color=rust,strokeWidth=1.5.dp)
                else Symbol(R.drawable.ic_ai,size=16,color=rust)
                Text(if(s.indexing||s.paused||!s.enabled)s.status else "Gemini 4 Neon  ·  "+s.status,
                    Modifier.weight(1f),fontSize=13.sp,color=grey,maxLines=1,overflow=TextOverflow.Ellipsis)
                Symbol(R.drawable.ic_chevron,"Manage AI",17,grey)
            }
            HorizontalDivider(color=line)
        }
        Box(Modifier.fillMaxWidth().weight(1f)){
            if(turns.isEmpty() && s.live==null){
                Welcome(s,configure={show(setup)},suggest={draft=it})
            } else key(s.selected) {
                val list=rememberLazyListState()
                LaunchedEffect(turns.size,s.live!=null){if(s.live!=null)list.scrollToItem(0)}
                LazyColumn(Modifier.fillMaxSize(),state=list,reverseLayout=true,verticalArrangement=Arrangement.Top,
                    contentPadding=PaddingValues(horizontal=21.dp,vertical=15.dp)){
                    s.live?.let { item(key="live"){Exchange(it,true,play)} }
                    items(turns.size,key={turns.lastIndex-it}){i-> Exchange(turns[turns.lastIndex-i],false,play) }
                }
            }
        }
        if(s.error.isNotBlank())ErrorLine(ai)
        if(s.canAsk||s.busy){
            Composer(draft,{draft=it},s.busy){
                if(s.busy)ai.stopChat()
                else if(draft.isNotBlank()){focus.clearFocus();submitted=draft;ai.send(draft.trim());draft=""}
            }
        }else if(turns.isNotEmpty()){
            Column(Modifier.padding(horizontal=22.dp,vertical=8.dp)){
                Action(if(s.keyHint.isBlank())"Add API key" else "Manage AI"){show(setup)}
            }
        }
    }
    val active=panel?:return
    ModalBottomSheet(onDismissRequest={panel=null},containerColor=paper,contentColor=ink,tonalElevation=0.dp,
        sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)){
        key(active){
            val target=s.threads.find {it.id==editing}
            val close={panel=null}
            if(active==AiPanel.CHATS){
                History(ai,close){id,p->editing=id;panel=p}
            }else Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start=24.dp,end=24.dp,bottom=24.dp),horizontalAlignment=Alignment.CenterHorizontally,
                verticalArrangement=Arrangement.spacedBy(14.dp)){
                if(s.error.isNotBlank())ErrorLine(ai)
                when(active){
                    AiPanel.SETTINGS -> Preferences(ai,close){panel=it}
                    AiPanel.KEY -> EditField(if(s.keyHint.isEmpty())"Add API key" else "Replace API key",
                        "Gemini API key",true,"","Google Gemini only. Your key stays encrypted on this phone. Saving it won’t start indexing.") {
                        ai.saveKey(it);panel=null
                    }
                    AiPanel.REMOVE -> Confirm("Remove API key?","AI will turn off. Your local index and chats will remain.","Remove",close) {
                        ai.saveKey("")
                    }
                    AiPanel.CHOOSE -> Choose(s){trial->
                        if(!s.enabled)ai.enable(true)
                        ai.startIndex(trial)
                        panel=null
                    }
                    AiPanel.CLEAR -> Confirm("Delete search index?","Your recordings and chats will remain. Building a new index will use your API quota again.","Delete index",close){ai.deleteIndex()}
                    AiPanel.RENAME -> if(target!=null)EditField("Rename chat","Chat title",false,target.title,""){
                        ai.rename(target.id,it);panel=AiPanel.CHATS
                    }
                    AiPanel.DELETE -> if(target!=null)Confirm("Delete chat?","“${target.title}” will be permanently deleted. Your audio will remain.","Delete",close){ai.deleteChat(target.id)}
                    AiPanel.CHATS -> Unit
                }
                if(active in listOf(AiPanel.KEY,AiPanel.RENAME,AiPanel.CHOOSE))Link("Cancel"){panel=null}
            }
        }
    }
}

@Composable private fun ErrorLine(ai:AiActions){
    Row(Modifier.fillMaxWidth().background(inset).padding(start=16.dp),verticalAlignment=Alignment.CenterVertically){
        Text(ai.state.error,Modifier.weight(1f).padding(vertical=8.dp),color=rust,fontSize=13.sp,lineHeight=19.sp)
        IconButton(ai::dismissError){Symbol(R.drawable.ic_close,"Dismiss message",18)}
    }
}

@Composable private fun Welcome(s:AiState,configure:()->Unit,suggest:(String)->Unit){
    BoxWithConstraints(Modifier.fillMaxSize()){
        val large=maxHeight>=410.dp
        val art=(maxHeight*.27f).coerceAtMost(184.dp)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=maxHeight)
            .padding(vertical=20.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center){
            if(large)Image(painterResource(R.drawable.ink),null,Modifier.fillMaxWidth().height(art),
                contentScale=ContentScale.Crop,colorFilter=if(night)nightInk else ColorFilter.tint(paper,BlendMode.Modulate))
            Column(Modifier.widthIn(max=440.dp).padding(horizontal=27.dp,vertical=20.dp),
                horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(13.dp)){
                when {
                    s.canAsk -> {
                        Heading("Ask your journal",30)
                        Small("Answers link back to the moments you recorded.",size=14)
                        for(question in listOf("What kept coming up this week?","What have I said about discipline?")){
                            OutlinedButton({suggest(question)},border=BorderStroke(1.dp,outline)){
                                Small(question,color=ink,size=14)
                            }
                        }
                    }
                    s.keyHint.isEmpty() -> {
                        Heading("Ask your journal",30)
                        Small("Find a thought across recordings and listen to the exact moment you said it.",size=15)
                        Action("Add API key",onClick=configure)
                        Small("Uses Google Gemini 4 Neon with a paid API key. AI stays off until you enable it.")
                    }
                    s.indexing || s.paused -> {
                        Heading(if(s.paused)"Indexing paused" else "Preparing your journal")
                        Small(s.progress.current.ifBlank{"You can ask as soon as the first excerpt is ready."})
                        Link("Manage indexing",onClick=configure)
                    }
                    else -> {
                        Heading(when { s.count==0 -> "Your journal is empty"; s.progress.chunks>0 -> "AI is off"; else -> "Choose what to index" })
                        Small(when {
                            s.count==0 -> "Record or import audio, then return here to choose what Gemini can search."
                            s.progress.chunks>0 -> "Your index is saved. Enable AI to ask another question."
                            else -> "Indexing sends audio to Google. You’ll see the estimated usage before you start."
                        },size=14)
                        if(s.count>0)Action(if(s.progress.chunks>0)"Manage AI" else "Choose recordings",onClick=configure)
                    }
                }
            }
        }
    }
}

@Composable private fun Composer(text:String,change:(String)->Unit,busy:Boolean,submit:()->Unit){
    val shape=RoundedCornerShape(28.dp)
    Row(Modifier.padding(horizontal=16.dp,vertical=8.dp).border(1.dp,outline,shape)
        .padding(start=18.dp,end=5.dp,top=5.dp,bottom=5.dp),verticalAlignment=Alignment.CenterVertically){
        BasicTextField(text,{change(it.take(4000))},Modifier.weight(1f).semantics{contentDescription="Question"}
            .padding(end=8.dp,top=9.dp,bottom=9.dp),maxLines=4,cursorBrush=SolidColor(red),
            textStyle=TextStyle(fontFamily=sans,fontSize=16.sp,lineHeight=22.sp,color=ink),
            keyboardOptions=KeyboardOptions(capitalization=KeyboardCapitalization.Sentences,imeAction=ImeAction.Send),
            keyboardActions=KeyboardActions(onSend={if(!busy)submit()}),
            decorationBox={inner->Box{if(text.isEmpty()) Small("Ask a question…",size=15);inner()}})
        Box(Modifier.size(46.dp).clip(CircleShape).background(if(busy||text.isNotBlank())ink else inset)
            .clickable(enabled=busy||text.isNotBlank(),role=Role.Button,onClick=submit),Alignment.Center){
            if(busy)Box(Modifier.size(14.dp).background(paper,RoundedCornerShape(3.dp)).semantics{contentDescription="Stop answer"})
            else Symbol(R.drawable.ic_up,"Send question",22,if(text.isBlank())grey else paper)
        }
    }
}

@Composable private fun Exchange(turn:AiTurn,live:Boolean,play:(AiHit)->Unit){
    Column(Modifier.fillMaxWidth().padding(vertical=10.dp)){
        Text(turn.question,Modifier.align(Alignment.End).padding(start=33.dp,bottom=16.dp)
            .background(inset,RoundedCornerShape(19.dp,19.dp,5.dp,19.dp)).padding(horizontal=16.dp,vertical=12.dp),
            fontSize=16.sp,lineHeight=23.sp,color=ink)
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
            Symbol(R.drawable.ic_ai,size=17,color=rust)
            Text("Stoic",fontSize=15.sp,color=ink,fontWeight=FontWeight.SemiBold)
            if(live)CircularProgressIndicator(Modifier.size(14.dp).semantics{contentDescription="Generating answer"},color=rust,strokeWidth=1.5.dp)
        }
        for(step in turn.steps){
            var expanded by remember{mutableStateOf(false)}
            Row(Modifier.fillMaxWidth().clickable(enabled=step.detail.isNotBlank()){expanded=!expanded}
                .heightIn(min=42.dp),verticalAlignment=Alignment.CenterVertically) {
                Text(step.label,Modifier.weight(1f),color=grey,fontSize=14.sp,lineHeight=20.sp)
                if(step.detail.isNotBlank())Box(Modifier.rotate(if(expanded)180f else 0f)){
                    Symbol(R.drawable.ic_chevron,if(expanded)"Collapse details" else "Expand details",18,grey)
                }
            }
            if(expanded)Text(step.detail,Modifier.padding(start=9.dp,bottom=10.dp),color=grey,fontSize=14.sp,lineHeight=21.sp)
        }
        if(turn.answer.isNotBlank()) {
            val accent=rust
            val annotated=buildAnnotatedString{
                append(turn.answer)
                for(match in Regex("""\[(\d+)]""").findAll(turn.answer)){
                    val n=match.groupValues[1].toIntOrNull()?:continue
                    val hit=turn.sources.getOrNull(n-1)?:continue
                    addLink(LinkAnnotation.Clickable("source$n",TextLinkStyles(SpanStyle(color=accent,fontWeight=FontWeight.SemiBold))){play(hit)},
                        match.range.first,match.range.last+1)
                }
            }
            SelectionContainer{Text(annotated,Modifier.padding(top=7.dp),fontSize=16.sp,lineHeight=25.sp,color=ink)}
        }
        if(turn.sources.isNotEmpty()){
            Text("SOURCES",Modifier.padding(top=19.dp,bottom=6.dp),color=grey,fontSize=11.sp,letterSpacing=1.8.sp,fontWeight=FontWeight.SemiBold)
            turn.sources.forEachIndexed {i,hit->
                HorizontalDivider(color=line)
                var expanded by remember(hit){mutableStateOf(false)}
                Row(Modifier.fillMaxWidth().clickable(role=Role.Button){play(hit)}.padding(vertical=8.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(11.dp)) {
                    Box(Modifier.size(37.dp).border(1.dp,outline,CircleShape),Alignment.Center){
                        Symbol(R.drawable.ic_play,"Play source ${i+1}",15)
                    }
                    Column(Modifier.weight(1f)){
                        Text(hit.title,maxLines=2,overflow=TextOverflow.Ellipsis,fontWeight=FontWeight.Medium,color=ink)
                        Text(clock(hit.startMs)+"–"+clock(hit.endMs)+"  ·  "+stamp(hit.added).substringBefore(" ·"),
                            fontSize=12.sp,lineHeight=19.sp,color=grey)
                    }
                    Small("[${i+1}]",color=rust)
                    IconButton({expanded=!expanded},Modifier.rotate(if(expanded)180f else 0f)){
                        Symbol(R.drawable.ic_chevron,"Source ${i+1} details",18,grey)
                    }
                }
                if(expanded){
                    Text("Duration  "+clock(hit.durationMs)+"\nRecorded  "+stamp(hit.added)+"\nIndexed  "+stamp(hit.embedded),
                        Modifier.padding(start=48.dp,bottom=13.dp),fontSize=13.sp,lineHeight=21.sp,color=grey)
                }
            }
        }
    }
}

@Composable private fun Preferences(ai:AiActions,close:()->Unit,open:(AiPanel)->Unit){
    val s=ai.state
    Heading("AI settings")
    Small("Google Gemini 4 Neon  ·  Embedding 2")
    HorizontalDivider(color=line)
    Row(verticalAlignment=Alignment.CenterVertically){
        Column(Modifier.weight(1f)){
            Text("Gemini API key",color=ink,fontWeight=FontWeight.Medium)
            Small(s.keyHint.ifEmpty{"No key saved"})
        }
        Link(if(s.keyHint.isEmpty())"Add key" else "Replace",!s.busy){open(AiPanel.KEY)}
        if(s.keyHint.isNotEmpty())IconButton({open(AiPanel.REMOVE)},enabled=!s.busy){
            Symbol(R.drawable.ic_trash,"Remove API key",19,grey)
        }
    }
    if(s.keyHint.isNotEmpty()){
        HorizontalDivider(color=line)
        Row(Modifier.fillMaxWidth().toggleable(s.enabled,role=Role.Switch,onValueChange=ai::enable),
            verticalAlignment=Alignment.CenterVertically){
            Text("Enable AI",Modifier.weight(1f),color=ink,fontSize=16.sp,fontWeight=FontWeight.Medium)
            Switch(s.enabled,onCheckedChange=null,colors=SwitchDefaults.colors(
                checkedTrackColor=rust,checkedThumbColor=paper,uncheckedTrackColor=inset,uncheckedThumbColor=grey,uncheckedBorderColor=outline))
        }
        Text("Google processes your questions, relevant chat history and audio excerpts. Indexing sends selected recordings to Google. API charges may apply.",
            color=grey,fontSize=14.sp,lineHeight=21.sp)
    }
    val p=s.progress
    if(s.enabled || p.chunks>0 || s.paused){
        HorizontalDivider(color=line)
        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(7.dp)){
            Text("Search index",fontWeight=FontWeight.Medium,color=ink,fontSize=16.sp)
            Text("${p.done} of ${p.total} indexed  ·  ${p.chunks} excerpts",color=grey,fontSize=14.sp)
            if(s.indexing||s.paused){
                LinearProgressIndicator(progress={p.done.toFloat()/p.total.coerceAtLeast(1)},modifier=Modifier.fillMaxWidth(),
                    color=rust,trackColor=inset)
                Text(if(s.paused)"Paused" else p.current.ifBlank{"Indexing…"},color=grey,fontSize=13.sp,
                    maxLines=2,overflow=TextOverflow.Ellipsis)
            }
            if(s.enabled && s.autoIndex)Text("New recordings and extensions are included automatically.",color=grey,fontSize=13.sp,lineHeight=18.sp)
        }
        if(s.enabled && s.keyHint.isNotEmpty()){
            when {
                s.indexing -> Action("Pause indexing",onClick=ai::pauseIndex)
                s.paused -> Action("Resume indexing",onClick=ai::resumeIndex)
                s.autoIndex -> Action("Pause automatic indexing",onClick=ai::pauseIndex)
                s.count>0 -> Action(if(s.trial)"Index all recordings" else "Choose recordings",!s.busy){open(AiPanel.CHOOSE)}
            }
        }
        if(p.chunks>0 || s.paused || s.autoIndex)Link("Delete index",!s.busy){open(AiPanel.CLEAR)}
    }
    Link("Done",onClick=close)
}

@Composable private fun Choose(s:AiState,start:(Boolean)->Unit){
    var trial by remember{mutableStateOf(!s.trial)}
    val n=if(trial)minOf(5,s.count) else s.count
    val duration=if(trial)s.trialMs else s.totalMs
    val estimate=maxOf(n,ceil(duration/12000.0).toInt())
    Heading("Index recordings")
    Text("This enables AI and sends the selected audio to Google. Questions, relevant chat history and matching excerpts are also sent when you chat. Google may charge your API account.",
        color=grey,fontSize=14.sp,lineHeight=21.sp)
    for(five in listOf(true,false)){
        val label=if(five)"Most recent · ${minOf(5,s.count)}" else "All · ${s.count}"
        Row(Modifier.fillMaxWidth().clickable(role=Role.RadioButton){trial=five}.padding(vertical=5.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)){
            RadioButton(trial==five,null,colors=RadioButtonDefaults.colors(selectedColor=rust,unselectedColor=grey))
            Column(Modifier.weight(1f)){
                Text(label,fontWeight=FontWeight.Medium,color=ink)
                Text(if(five)"One-time indexing" else "Also index future recordings and extensions",color=grey,fontSize=13.sp,lineHeight=19.sp)
            }
        }
    }
    HorizontalDivider(color=line)
    Small(clock(duration)+" of audio  ·  About $estimate excerpts",color=ink,size=14)
    Small("Estimate for a full pass. Already indexed excerpts are skipped. Your search index and chats are encrypted on this phone.")
    Action("Start indexing",n>0){start(trial)}
}

@Composable private fun EditField(title:String,label:String,password:Boolean,initial:String,note:String,save:(String)->Unit){
    // Deliberately not saveable. A pasted key must never enter saved instance state.
    var value by remember{mutableStateOf(initial)}
    val valid=value.isNotBlank() && (!password || (value.trim().length in 12..512 && value.trim().all { it.code in 33..126 }))
    Heading(title)
    if(note.isNotEmpty())Small(note,size=14)
    BasicTextField(value,{value=it.take(if(password)512 else 100)},
        Modifier.fillMaxWidth().semantics{contentDescription=label}.padding(vertical=14.dp),singleLine=true,
        visualTransformation=if(password)PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions=KeyboardOptions(keyboardType=if(password)KeyboardType.Password else KeyboardType.Text,
            imeAction=ImeAction.Done,autoCorrectEnabled=false),
        keyboardActions=KeyboardActions(onDone={if(valid)save(value.trim())}),
        textStyle=TextStyle(fontFamily=sans,fontSize=16.sp,color=ink),cursorBrush=SolidColor(red),
        decorationBox={inner->Box{if(value.isEmpty())Text(label,color=grey);inner()}})
    HorizontalDivider(color=outline)
    if(password && value.isNotBlank() && !valid)Small("Enter a complete Gemini API key.",color=rust)
    Action(if(password)"Save key" else "Save",valid){save(value.trim())}
}

@Composable private fun Confirm(title:String,note:String,label:String,close:()->Unit,confirm:()->Unit){
    Heading(title)
    Small(note,size=14)
    Action(label){confirm();close()}
    Link("Cancel",onClick=close)
}

@Composable private fun History(ai:AiActions,close:()->Unit,edit:(String,AiPanel)->Unit){
    val s=ai.state
    Column(Modifier.fillMaxWidth().padding(horizontal=22.dp),horizontalAlignment=Alignment.CenterHorizontally){
        Heading("Your chats")
        Link("New chat",!s.busy){ai.select("");close()}
        if(s.busy)Small("Stop the current answer before changing chats.")
        LazyColumn(Modifier.fillMaxWidth().weight(1f,fill=false),contentPadding=PaddingValues(bottom=26.dp)){
            items(s.threads,key={it.id}){thread->
                HorizontalDivider(color=line)
                Row(Modifier.fillMaxWidth().heightIn(min=64.dp),verticalAlignment=Alignment.CenterVertically){
                    Text(thread.title,Modifier.weight(1f).clickable(enabled=!s.busy){ai.select(thread.id);close()}.padding(vertical=15.dp),
                        color=if(s.selected==thread.id)rust else ink,fontSize=16.sp,lineHeight=22.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                    IconButton({edit(thread.id,AiPanel.RENAME)},enabled=!s.busy){Symbol(R.drawable.ic_rename,"Rename ${thread.title}",19,grey)}
                    IconButton({edit(thread.id,AiPanel.DELETE)},enabled=!s.busy){Symbol(R.drawable.ic_trash,"Delete ${thread.title}",19,grey)}
                }
            }
        }
    }
}
