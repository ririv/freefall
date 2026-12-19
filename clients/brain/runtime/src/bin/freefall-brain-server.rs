//! v1 WebSocket host for the shared Rust Brain, using upstream protocol,
//! media, owner proof and safety rules. Model I/O uses the system curl
//! executable (HTTPS only); no Python or model keys in process arguments.
use freefall_brain_runtime::{model,facts,session::Session};
use freefall_client_core::{lines::{self,Line},media,owner,protocol::{self,brain::{self,ClientEvent},Mode}};
use freefall_gate::{Command,Platform,Rules,Action};
use serde_json::{Value,json};
use std::{io::{Write,Read,ErrorKind},net::{TcpListener,TcpStream,SocketAddr},process::{Command as Process,Stdio},sync::mpsc::{self,Receiver},time::{Duration,Instant}};
use tungstenite::{Message,WebSocket,Error,handshake::server::{Request,Response,ErrorResponse},protocol::{CloseFrame,frame::coding::CloseCode}};
type Result<T>=std::result::Result<T,String>;
type Ws=WebSocket<TcpStream>;

#[derive(Clone)]
struct Api{base:String,key:String,model:String}
impl Api{
    fn new(prefix:&str)->Result<Self>{
        let get=|k:&str|std::env::var(format!("FREEFALL_{prefix}_{k}")).map_err(|_|format!("missing FREEFALL_{prefix}_{k}"));
        let base=get("BASE")?.trim_end_matches('/').to_owned();
        if !base.starts_with("https://")||base[8..].is_empty()||base.contains(['\n','\r','?','#','@','\\',' ']){return Err("API base must be HTTPS without credentials/query".into());}
        let key=get("KEY")?;let model=get("MODEL")?;
        if key.is_empty()||key.len()>4096||!key.bytes().all(|b|(33..=126).contains(&b))||model.is_empty(){return Err("invalid API configuration".into());}
        Ok(Self{base,key,model})
    }
    fn post(&self,path:&str,body:&Value)->Result<String>{
        // curl config is sent on stdin to keep the API key out of argv and
        // does not inherit ~/.curlrc. Redirects and non-HTTPS are disabled.
        let config=format!("url = {}\nheader = {}\nheader = \"Content-Type: application/json\"\ndata-binary = {}\n",
            json!(format!("{}{path}",self.base)),json!(format!("Authorization: Bearer {}",self.key)),json!(body.to_string()));
        let mut p=Process::new(if cfg!(windows){"curl.exe"}else{"curl"})
            .args(["--disable","--config","-","--proto","=https","--max-redirs","0","--max-time","25","--max-filesize","1048576","--fail","--silent"])
            .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::null()).spawn().map_err(|_|"curl unavailable")?;
        let mut input=p.stdin.take().ok_or("curl stdin unavailable")?;
        if input.write_all(config.as_bytes()).is_err(){let _=p.kill();let _=p.wait();return Err("model transport failed".into());}
        drop(input);
        let mut output=Vec::new();
        if let Some(stdout)=p.stdout.take(){let _=stdout.take(1_048_577).read_to_end(&mut output).map_err(|_|"model transport failed")?;}
        if output.len()>1_048_576{let _=p.kill();let _=p.wait();return Err("model reply too large".into());}
        if !p.wait().map_err(|_|"model transport failed")?.success(){return Err("model HTTP request failed".into());}
        String::from_utf8(output).map_err(|_|"invalid provider encoding".into())
    }
}
fn b64(data:&[u8])->String{
    const A:&[u8]=b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out=String::with_capacity(data.len().div_ceil(3)*4);
    for c in data.chunks(3){let x=c[0] as usize;let y=c.get(1).copied().unwrap_or(0) as usize;let z=c.get(2).copied().unwrap_or(0) as usize;
        out.push(A[x>>2] as char);out.push(A[((x&3)<<4)|(y>>4)] as char);
        out.push(if c.len()>1{A[((y&15)<<2)|(z>>6)] as char}else{'='});
        out.push(if c.len()>2{A[z&63] as char}else{'='});}
    out
}
#[derive(Clone)]
struct Settings{planner:Api,decider:Option<Api>,protocol:String,allow_drive:bool,token:Option<String>,owner:Option<String>}
struct Wire{ws:Ws,session:String,started:Instant,id:u64}
impl Wire{
    fn send(&mut self,kind:&str,data:Value)->Result<()>{
        self.id+=1;
        let s=brain::encode_brain(kind,&format!("b{}",self.id),&self.session,self.started.elapsed().as_secs_f64(),&data)?;
        self.ws.send(Message::text(s)).map_err(|_|"client disconnected".into())
    }
    fn error(&mut self,message:&str)->Result<()>{self.send("error",json!({"code":"rust_brain","message":message}))}
}
#[derive(Clone)]
struct Frame{seq:u64,width:u32,height:u32,display:u32,jpeg:Vec<u8>,app:String,table:Option<String>,elements:Value}
struct Reply{step:Value,done:Option<f64>,risk:Option<f64>}
fn check_decision(cfg:&Settings,name:&str,obs:&Value,detail:&str)->Option<f64>{
    let d=cfg.decider.as_ref()?;
    let mut ctx=obs.clone();ctx["detail"]=json!(detail);
    let ctx=facts::decision_context(&ctx).ok()?.as_str()?.to_owned();
    let body=model::decision_body(&json!({"model":d.model,"protocol":cfg.protocol,"question":name,"context":ctx,"image":obs["image"]})).ok()?;
    let raw=d.post(if cfg.protocol=="decisions"{"/decisions"}else{"/chat/completions"},&body).ok()?;
    model::decision_parse(&raw,&cfg.protocol,name).ok()
}
fn model_round(cfg:Settings,obs:Value)->Result<Reply>{
    let (plan,done)=std::thread::scope(|s|{
        let done=s.spawn(||check_decision(&cfg,"step_done",&obs,""));
        let plan=model::plan_body(&obs).and_then(|b|cfg.planner.post("/chat/completions",&b)).and_then(|raw|model::plan_parse(&raw));
        (plan,done.join().unwrap_or(None))
    });
    let step=plan?;
    let risk=check_decision(&cfg,"risk",&obs,step["line"].as_str().unwrap_or(""));
    Ok(Reply{step,done,risk})
}
// Apply upstream desktop hard-deny/always-confirm gate. No held input is
// accepted by this server, and its own output is one line per round.
fn gate(line:&Line,platform:&str)->Result<bool>{
    let platform=match platform{"windows"=>Platform::Windows,"macos"=>Platform::Macos,_=>Platform::Linux};
    let cmd=match line{
        Line::Type{text}=>Command{verb:"type".into(),text:Some(text.clone()),..Default::default()},
        Line::TypeElement{text,..}=>Command{verb:"el_type".into(),text:Some(text.clone()),..Default::default()},
        Line::Press{keys}=>Command{verb:"press".into(),keys:Some(keys.clone()),..Default::default()},
        Line::Hold{..}|Line::Release{..}=>return Err("held input is not supported by this host".into()),
        _=>Command::default()
    };
    match Rules::new(platform).rule_check(&cmd,&[]){
        Some(v) if v.action==Action::Deny=>Err("upstream gate denied command".into()),
        Some(v) if v.action==Action::Confirm=>Ok(true),
        _=>Ok(false)
    }
}
struct Work{frame:Frame,rx:Receiver<Result<Reply>>}
struct Pending{frame:Frame,id:String,cmd:Value,confirm:Option<Instant>,sent:Instant}
fn finish(w:&mut Wire,task:&mut Option<(String,Session)>,message:&str,ok:bool)->Result<()>{
    if let Some((title,_))=task.take(){
        w.send("say",json!({"text":message}))?;
        w.send("task.updated",json!({"task_id":1,"state":if ok{"done"}else{"stopped"},"title":title,"notes":[message],"origin":"user"}))?;
    }
    Ok(())
}
fn handle(mut w:Wire,cfg:Settings)->Result<()>{
    let first=match w.ws.read().map_err(|_|"session handshake failed")?{Message::Text(s)=>brain::Incoming::parse(s.as_str())?,_=>return Err("session.create required".into())};
    let ClientEvent::SessionCreate(create)=first.event else{return Err("session.create required".into());};
    let mut created=json!({"session":w.session,"brain":"freefall-rust","provider":cfg.planner.model,"decider":cfg.decider.as_ref().map(|d|d.model.clone()),"stt":"off","routines":false});
    if let Some(secret)=&cfg.owner{
        let nonce=create.owner_nonce.as_deref().filter(|n|n.len()>=32&&n.len()<=128&&n.bytes().all(|c|c.is_ascii_alphanumeric())).ok_or("owner nonce required")?;
        let proof=create.owner_proof.as_deref().ok_or("owner proof required")?;
        if !owner::matches(proof,&owner::proof(secret,owner::Role::App,nonce)){return Err("owner proof mismatch".into());}
        created["owner_proof"]=json!(owner::proof(secret,owner::Role::Brain,nonce));
    }
    let mode=create.mode;
    if !create.modes.contains(&mode)||matches!(mode,Mode::Drive)&&(!cfg.allow_drive||create.drive_consent!=Some(true)){
        return Err("drive requires server and session consent".into());
    }
    // Background is target-scoped and must also be explicitly enabled.
    if mode==Mode::Background&&(!cfg.allow_drive||create.target_app.is_none()){return Err("background needs configured target and drive opt-in".into());}
    let drive=matches!(mode,Mode::Drive|Mode::Background);
    let platform=serde_json::to_value(create.platform).ok().and_then(|v|v.as_str().map(str::to_owned)).unwrap_or_else(||"macos".into());
    let bound=create.target_app;
    let android=create.android_apps.unwrap_or_default();
    if platform=="android"&&android.is_empty(){return Err("Android app scope is required".into());}
    let mut app=bound.clone().unwrap_or_else(||if platform=="android"{String::new()}else{"desktop".into()});
    let mut scope_ok=platform!="android"&&bound.is_none();
    w.send("session.created",created)?;
    w.ws.get_ref().set_read_timeout(Some(Duration::from_millis(100))).map_err(|_|"socket timeout setup failed")?;
    let mut work:Option<Work>=None;let mut pending:Option<Pending>=None;let mut task:Option<(String,Session)>=None;
    let mut image:Option<(u64,Vec<u8>)>=None;let mut meta:Option<(u64,u32,u32,u32)>=None;
    let mut table:Option<(u64,String,Value)>=None;let mut after=0u64;let mut observed=Instant::now();
    loop{
        match w.ws.read(){
            Ok(Message::Text(s))=>{
                let incoming=brain::Incoming::parse(s.as_str())?;
                if incoming.session.as_deref().is_some_and(|id|id!=w.session){return Err("session ID mismatch".into());}
                match incoming.event{
                    ClientEvent::InputTextAppend(t)=>{
                        if t.routine_only==Some(true){w.error("Saved routines are not supported")?;continue;}
                        if task.is_some()||work.is_some()||pending.is_some(){w.error("Stop current task before starting another")?;continue;}
                        let title=t.text.trim().chars().take(4000).collect::<String>();
                        if title.is_empty(){continue;}
                        task=Some((title.clone(),Session::new(title.clone(),cfg.decider.is_some(),drive,after)));
                        w.send("task.updated",json!({"task_id":1,"state":"active","title":title,"origin":"user"}))?;
                    },
                    ClientEvent::ClientState(c)=>{
                        let next=c.frontmost_app.unwrap_or_else(||if bound.is_none()&&platform!="android"{"desktop".into()}else{String::new()});
                        scope_ok=c.frames_held.is_none()&&c.held.is_empty()&&(!drive||c.drive_consent!=Some(false))
                            &&(platform!="android"||android.contains(&next))&&(bound.as_ref().is_none_or(|b|b==&next)||mode==Mode::Background);
                        app=next;
                        if !scope_ok&&task.is_some(){work=None;pending=None;finish(&mut w,&mut task,"Client scope or consent changed",false)?;}
                    },
                    ClientEvent::FrameMeta(m)=>{if let (Some(a),Some(b))=(m.width,m.height){if a>0&&b>0&&a<=32768&&b<=32768{meta=Some((m.seq,a,b,m.display.unwrap_or(1)));observed=Instant::now();}}},
                    ClientEvent::AxElements(a)=>{
                        if a.unchanged==Some(true){
                            if let Some((_,_,prior))=table.take(){table=Some((a.frame_seq,a.table,prior));}
                        }else{table=Some((a.frame_seq,a.table,json!(a.elements.unwrap_or_default())));}
                    },
                    ClientEvent::CommandResults(r)=>{
                        if let Some(p)=pending.as_ref(){
                            if p.confirm.is_none(){
                                if let Some(result)=r.results.iter().find(|r|r.cmd_id==p.id){
                                    let seq=p.frame.seq;after=image.as_ref().map_or(seq,|x|x.0).max(seq);
                                    if let Some((_,s))=task.as_mut(){s.event(&json!({"kind":"ack","seq":seq,"ok":result.ok,"after":after,"error":result.error}))?;}
                                    pending=None;
                                }
                            }
                        }
                    },
                    ClientEvent::ConfirmReply(r)=>{
                        if let Some(p)=pending.as_mut().filter(|p|p.id==r.confirm_id&&p.confirm.is_some()){
                            let fresh=scope_ok&&app==p.frame.app&&image.as_ref().is_some_and(|(_,b)|*b==p.frame.jpeg)
                                &&p.confirm.is_some_and(|t|t.elapsed()<Duration::from_secs(20));
                            if r.approved&&fresh{p.confirm=None;p.sent=Instant::now();w.send("computer.commands",json!({"cmds":[p.cmd]}))?;}
                            else{pending=None;finish(&mut w,&mut task,"Action declined or observation changed",false)?;}
                        }
                    },
                    ClientEvent::InputNack(_)|ClientEvent::TaskFinish(_)|ClientEvent::TaskDismiss(_)=>{
                        work=None;pending=None;finish(&mut w,&mut task,"Task stopped",false)?;
                    },
                    ClientEvent::LiveStart(_)=>w.send("live.state",json!({"on":false,"error":"Use the Android direct Realtime adapter; server Live not implemented"}))?,
                    ClientEvent::InputAudioEnd=>w.send("error",json!({"code":"audio","message":"Use direct voice or local transcription","speech_fallback":true}))?,
                    ClientEvent::LiveStop=>w.send("live.state",json!({"on":false}))?,
                    ClientEvent::TaskActivate(_)=>w.error("Task history activation not supported by this host")?,
                    ClientEvent::SessionCreate(_)=>return Err("duplicate session".into()),
                    _=>{}
                }
            },
            Ok(Message::Binary(b))=>{
                if let Ok((kind,_,seq,payload))=media::decode(&b){
                    if kind==media::MediaKind::ScreenFrame&&scope_ok&&payload.len()<=6*1024*1024&&image.as_ref().is_none_or(|old|seq as u64>old.0){
                        image=Some((seq as u64,payload.to_vec()));observed=Instant::now();
                    }
                }
            },
            Ok(Message::Close(_))=>return Ok(()),
            Ok(_)=>{},
            Err(Error::Io(e)) if matches!(e.kind(),ErrorKind::WouldBlock|ErrorKind::TimedOut)=>{},
            Err(_)=>return Ok(())
        }
        if pending.as_ref().is_some_and(|p|p.sent.elapsed()>Duration::from_secs(30)){
            pending=None;finish(&mut w,&mut task,"Device result or confirmation timed out",false)?;
        }
        if let Some(job)=work.as_ref(){
            match job.rx.try_recv(){
                Ok(reply)=>{
                    let f=job.frame.clone();work=None;
                    if let Some((_,s))=task.as_mut(){
                        if !scope_ok||app!=f.app||image.as_ref().is_none_or(|(_,b)|*b!=f.jpeg){
                            after=image.as_ref().map_or(f.seq,|x|x.0);
                            s.event(&json!({"kind":"restart","seq":after,"reason":"Observation changed"}))?;
                            continue;
                        }
                        let r=match reply{Ok(r)=>r,Err(e)=>{finish(&mut w,&mut task,&e,false)?;continue;}};
                        let next=s.event(&json!({"kind":"plan","seq":f.seq,"step":r.step}))?;
                        if cfg.decider.is_some(){s.event(&json!({"kind":"done","seq":f.seq,"value":r.done}))?;}
                        if next["effect"]=="check_risk"{s.event(&json!({"kind":"risk","seq":f.seq,"value":r.risk}))?;}
                        let out=s.event(&json!({"kind":"poll","seq":f.seq}))?;
                        match out["effect"].as_str(){
                            Some("retry")=>{after=image.as_ref().map_or(f.seq,|x|x.0);s.event(&json!({"kind":"restart","seq":after,"reason":"Completion not verified"}))?;},
                            Some("finish")=>{
                                let text=out["step"]["line"].as_str().filter(|l|l.starts_with("done ")).map(|l|l[5..].trim_matches('"')).unwrap_or("Task completed").to_owned();
                                finish(&mut w,&mut task,&text,true)?;
                            },
                            Some("execute")=>{
                                let line=out["step"]["line"].as_str().ok_or("missing planner command")?;
                                let parsed=lines::parse(line)?;
                                let force=match gate(&parsed,&platform){Ok(v)=>v,Err(e)=>{finish(&mut w,&mut task,&e,false)?;continue;}};
                                if matches!(parsed,Line::Open{..}){finish(&mut w,&mut task,"Opening another app is unavailable in server mode",false)?;continue;}
                                let id=format!("cmd-{}-{}",f.seq,w.id);
                                let mut cmd=json!({"cmd_id":id,"line":line,"seq":f.seq,"frame_seq":f.seq,"mode":mode.as_str()});
                                if let Some((x,y))=parsed.point(){
                                    if x<0||y<0||x>=f.width as i64||y>=f.height as i64{finish(&mut w,&mut task,"Command outside frame",false)?;continue;}
                                    cmd["target"]=json!({"x":x,"y":y,"display":f.display});
                                }
                                let n=match parsed{Line::PressElement{n}|Line::FocusElement{n}|Line::TypeElement{n,..}=>Some(n),_=>None};
                                if let Some(n)=n{
                                    if let Some(t)=&f.table{
                                        if !f.elements.as_array().is_some_and(|r|r.iter().any(|e|e["n"].as_u64()==Some(n as u64))){finish(&mut w,&mut task,"Element unavailable",false)?;continue;}
                                        cmd["element"]=json!({"table":t,"n":n});
                                    }else{finish(&mut w,&mut task,"Element table unavailable",false)?;continue;}
                                }
                                let confirm=drive&&(force||out["confirm"].as_bool().unwrap_or(true));
                                pending=Some(Pending{frame:f,id:id.clone(),cmd:cmd.clone(),confirm:confirm.then(Instant::now),sent:Instant::now()});
                                if confirm{w.send("confirm.request",json!({"confirm_id":id,"cmd_id":id,"summary":line,"countdown_s":20}))?;}
                                else{w.send("computer.commands",json!({"cmds":[cmd]}))?;}
                            },
                            _=>finish(&mut w,&mut task,"No actionable plan",false)?
                        }
                    }
                },
                Err(mpsc::TryRecvError::Disconnected)=>{work=None;finish(&mut w,&mut task,"Model worker stopped",false)?;},
                Err(mpsc::TryRecvError::Empty)=>{}
            }
        }
        if task.is_some()&&work.is_none()&&pending.is_none()&&scope_ok&&observed.elapsed()>Duration::from_millis(40){
            if let (Some((seq,jpeg)),Some((m,wid,hei,display)))=(&image,meta){
                if *seq==m&&m>after&&!app.is_empty(){
                    let (t,e)=table.as_ref().filter(|x|x.0==m).map(|(_,t,e)|(Some(t.clone()),e.clone())).unwrap_or((None,json!([])));
                    let f=Frame{seq:m,width:wid,height:hei,display,jpeg:jpeg.clone(),app:app.clone(),table:t,elements:e};
                    let (title,s)=task.as_mut().unwrap();
                    let begin=s.event(&json!({"kind":"begin","seq":m}))?;
                    if begin["effect"]=="finish"{finish(&mut w,&mut task,"Step limit reached",false)?;continue;}
                    // reducer state is echoed only for bounded history; never credentials.
                    let history=serde_json::to_value(&*s).unwrap_or_default()["history"].clone();
                    let apps=if platform=="android"{android.clone()}else{vec![app.clone()]};
                    let obs=json!({"model":cfg.planner.model,"platform":platform,"task":title,"apps":apps,"app":app,"width":wid,"height":hei,"elements":f.elements,"history":history,"image":format!("data:image/jpeg;base64,{}",b64(jpeg)),"stream":true});
                    let (tx,rx)=mpsc::channel();let cfg=cfg.clone();
                    std::thread::spawn(move||{let _=tx.send(model_round(cfg,obs));});
                    after=m;work=Some(Work{frame:f,rx});
                }
            }
        }
    }
}
fn main()->Result<()>{
    let planner=Api::new("PLANNER")?;
    let decider=if std::env::var("FREEFALL_DECIDER_MODEL").is_ok(){Some(Api::new("DECIDER")?)}else{None};
    let protocol=std::env::var("FREEFALL_DECIDER_PROTOCOL").unwrap_or("decisions".into());
    if !matches!(protocol.as_str(),"decisions"|"structured"){return Err("unknown decider protocol".into());}
    let settings=Settings{planner,decider,protocol,allow_drive:std::env::var("FREEFALL_ALLOW_DRIVE").as_deref()==Ok("1"),token:std::env::var("FREEFALL_SESSION_TOKEN").ok(),owner:std::env::var(owner::TOKEN_ENV).ok()};
    if settings.token.as_ref().is_some_and(|s|s.len()<32)||settings.owner.as_ref().is_some_and(|s|s.len()<32){return Err("session/owner token too short".into());}
    // Plain WebSocket is only accepted on loopback; a remote deployment
    // terminates TLS in a reverse proxy and sets a session token.
    let addr:SocketAddr=std::env::var("FREEFALL_LISTEN").unwrap_or("127.0.0.1:8765".into()).parse().map_err(|_|"invalid listen address")?;
    if !addr.ip().is_loopback(){return Err("use a TLS reverse proxy for remote access".into());}
    if settings.allow_drive&&settings.owner.is_none()&&settings.token.is_none(){return Err("drive requires a session or owner token".into());}
    let listen=TcpListener::bind(addr).map_err(|_|"cannot bind Brain server")?;
    eprintln!("Freefall Rust Brain listening on {addr}/v1/session");
    for incoming in listen.incoming(){
        let Ok(stream)=incoming else{continue};
        let _=stream.set_read_timeout(Some(Duration::from_secs(8)));let _=stream.set_write_timeout(Some(Duration::from_secs(8)));
        let token=settings.token.clone();
        let probe=std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        let probe_cb=probe.clone();
        let upgraded=tungstenite::accept_hdr(stream,move |request:&Request,response:Response|{
            let path=request.uri().path();
            if path=="/v1/freefall-probe"{probe_cb.store(true,std::sync::atomic::Ordering::Relaxed);return Ok(response);}
            if request.headers().get("origin").is_none()&&path==protocol::SESSION_PATH&&token.as_ref().is_none_or(|s|request.headers().get("authorization").and_then(|v|v.to_str().ok()).is_some_and(|h|owner::matches(h,&format!("Bearer {s}")))){return Ok(response);}
            let mut denied=ErrorResponse::new(Some("Forbidden".into()));*denied.status_mut()=tungstenite::http::StatusCode::FORBIDDEN;Err(denied)
        });
        if let Ok(mut ws)=upgraded{
            if probe.load(std::sync::atomic::Ordering::Relaxed){
                let _=ws.close(Some(CloseFrame{code:CloseCode::Policy,reason:"Freefall probe".into()}));continue;
            }
            let session=owner::random_hex()?;
            let wire=Wire{ws,session,started:Instant::now(),id:0};
            if let Err(e)=handle(wire,settings.clone()){eprintln!("Session ended: {e}");}
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn base64_padding(){
        assert_eq!(b64(b""),"");
        assert_eq!(b64(b"a"),"YQ==");
        assert_eq!(b64(b"ab"),"YWI=");
        assert_eq!(b64(b"abc"),"YWJj");
    }
}
