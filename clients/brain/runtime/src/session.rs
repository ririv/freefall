//! Task reducer shared by clients. The host supplies observations and model
//! replies, performs effects, and returns action results. The reducer never
//! authorizes a second command before the first result and a newer frame.
use serde::{Deserialize,Serialize};
use serde_json::{Value,json};
use freefall_client_core::lines::{self,Line};
use crate::{BrainResult,string};

const MAX_TURNS:u32=24;
fn valid(v:Option<f64>)->bool{v.is_some_and(|n|n.is_finite()&&(0.0..=1.0).contains(&n))}
pub fn policy(kind:&str,v:Option<f64>)->BrainResult<bool>{
    let valid=valid(v);
    let n=v.unwrap_or(0.0);
    Ok(match kind{"valid"=>valid,"early_done"=>valid&&n>=0.8,"verified_done"=>valid&&n>=0.5,
        "replan"=>valid&&n>=0.6,"ask_risk"=>!valid||n>=0.5,_=>return Err("unknown policy".into())})
}
#[derive(Clone,Debug,Serialize,Deserialize)]
pub struct Step{pub line:String,pub risky:bool,#[serde(default,skip_serializing_if="Option::is_none")]pub tool:Option<Value>}
#[derive(Clone,Debug,Serialize,Deserialize)]
struct Round{
    seq:u64, step:Option<Step>, done_ready:bool, done:Option<f64>,
    risk_required:bool, risk_ready:bool,risk:Option<f64>,
    replan_checked:bool,replan_pending:bool,
}
#[derive(Clone,Debug,Serialize,Deserialize)]
struct Pending{seq:u64,line:String}
#[derive(Clone,Debug,Serialize,Deserialize)]
pub struct Session {
    task:String,remote:bool,drive:bool,turns:u32,executed:u32,
    after:u64,history:Vec<String>,round:Option<Round>,pending:Option<Pending>,
}
impl Session{
    pub fn new(task:String,remote:bool,drive:bool,after:u64)->Self{
        Self{task,remote,drive,turns:0,executed:0,after,history:vec![],round:None,pending:None}
    }
    fn history(&mut self,entry:String){
        self.history.push(entry.chars().take(1000).collect());
        if self.history.len()>8 {self.history.remove(0);}
    }
    fn finish(&mut self){self.round=None;self.pending=None;self.task.clear();}
    fn retry(&mut self,seq:u64,reason:&str){self.round=None;self.after=self.after.max(seq);self.history(reason.into());}
    fn current(&mut self,seq:u64)->BrainResult<&mut Round>{
        self.round.as_mut().filter(|r|r.seq==seq).ok_or("obsolete model reply".into())
    }
    pub fn event(&mut self,v:&Value)->BrainResult<Value>{
        let kind=string(v,"kind")?;
        let seq=v.get("seq").and_then(Value::as_u64).unwrap_or(0);
        let remote=self.remote;
        let drive=self.drive;
        let value=v.get("value").and_then(Value::as_f64).filter(|n|valid(Some(*n)));
        Ok(match kind{
            "begin"=>{
                if self.task.trim().is_empty()||self.round.is_some()||self.pending.is_some()||seq<=self.after{
                    return Err("task needs a newer observation and no pending command".into());
                }
                if self.turns>=MAX_TURNS{
                    self.finish();return Ok(json!({"effect":"finish","reason":"Step limit reached"}));
                }
                self.turns+=1;
                self.round=Some(Round{seq,step:None,done_ready:!remote,done:None,risk_required:false,risk_ready:!remote,risk:None,replan_checked:false,replan_pending:false});
                json!({"effect":"plan","turn":self.turns,"check_done":remote})
            },
            "plan"=>{
                let r=self.current(seq)?;
                if r.step.is_some(){return Err("duplicate planner reply".into());}
                let step:Step=serde_json::from_value(v["step"].clone()).map_err(|_|"invalid step")?;
                let mutating=if let Some(tool)=&step.tool {
                    if tool["name"].as_str().is_none()||!tool["arguments"].is_object(){return Err("invalid tool step".into());}
                    true
                }else{
                    let line=lines::parse(&step.line).map_err(|_|"invalid command")?;
                    matches!(line,Line::Click{..}|Line::Double{..}|Line::Drag{..}|Line::Press{..}|Line::PressElement{..}|Line::Type{..}|Line::TypeElement{..}|Line::Open{..})
                };
                r.risk_required=remote&&drive&&mutating;
                r.risk_ready=!r.risk_required;r.step=Some(step);
                json!({"effect":if r.risk_required{"check_risk"}else{"poll"}})
            },
            "done"=>{let r=self.current(seq)?;if r.done_ready{return Err("duplicate completion reply".into());}r.done=value;r.done_ready=true;json!({"effect":"poll"})},
            "risk"=>{let r=self.current(seq)?;if !r.risk_required||r.risk_ready{return Err("unexpected risk reply".into());}r.risk=value;r.risk_ready=true;json!({"effect":"poll"})},
            "changed"=>{
                let r=self.current(seq)?;
                if remote&&!r.replan_checked{
                    r.replan_checked=true;r.replan_pending=true;json!({"effect":"check_replan"})
                }else{json!({"effect":"wait"})}
            },
            "replan"=>{
                let r=self.current(seq)?;
                if !r.replan_pending{return Err("unexpected replan reply".into());}
                r.replan_pending=false;
                if policy("replan",value)?{json!({"effect":"retry","reason":"Screen changed; re-plan from fresh observation"})}
                else{json!({"effect":"poll"})}
            },
            "poll"=>{
                let Some(r)=self.round.as_ref().filter(|r|r.seq==seq) else{return Ok(json!({"effect":"wait"}));};
                if !r.done_ready||r.replan_pending{return Ok(json!({"effect":"wait"}));}
                if drive&&self.executed>0&&policy("early_done",r.done)?{
                    let step=r.step.clone();self.finish();return Ok(json!({"effect":"finish","reason":"Task completed · decision model verified","step":step}));
                }
                let Some(step)=r.step.clone() else{return Ok(json!({"effect":"wait"}));};
                if !r.risk_ready{return Ok(json!({"effect":"wait"}));}
                let finished=step.tool.is_none()&&matches!(lines::parse(&step.line).map_err(|_|"invalid command")?,Line::NoInput{ref verb} if verb=="done");
                if finished{
                    if remote&&drive&&r.done.is_some()&&!policy("verified_done",r.done)?{
                        return Ok(json!({"effect":"retry","reason":"Decision model could not verify completion; inspect and try again"}));
                    }
                    let unverified=remote&&drive&&r.done.is_none();
                    self.finish();return Ok(json!({"effect":"finish","step":step,"unverified":unverified}));
                }
                let ask=r.risk_required&&policy("ask_risk",r.risk)?;
                self.pending=Some(Pending{seq,line:step.line.clone()});
                self.round=None;
                json!({"effect":"execute","step":step,"confirm":drive&&(step.tool.is_some()||step.risky||ask)})
            },
            "restart"=>{
                if self.pending.is_some(){return Err("cannot restart with pending device command".into());}
                self.retry(seq,string(v,"reason")?);json!({"effect":"wait"})
            },
            "ack"=>{
                let p=self.pending.as_ref().filter(|p|p.seq==seq).ok_or("obsolete device result")?;
                let ok=v["ok"].as_bool().ok_or("missing device result")?;
                let line=p.line.clone();
                let result=if ok {v["output"].as_str().unwrap_or("OK")} else {v["error"].as_str().unwrap_or("failed")};
                self.history(format!("{line} -> {result}"));
                if ok&&drive{self.executed+=1;}
                self.after=self.after.max(v["after"].as_u64().unwrap_or(seq)).max(seq);
                self.pending=None;json!({"effect":"wait"})
            },
            "finish"=>{self.finish();json!({"effect":"wait"})},
            _=>return Err("unknown task event".into())
        })
    }
}
/// Stateless host binding: the returned state must replace the input state
/// atomically. Hosts must serialize events on their task thread.
pub fn transition(v:&Value)->BrainResult<Value>{
    let event=&v["event"];
    let mut session=if string(event,"kind")?=="reset"{
        Session::new(string(event,"task")?.into(),event["remote"].as_bool().unwrap_or(false),event["drive"].as_bool().unwrap_or(false),event["after"].as_u64().unwrap_or(0))
    }else{
        serde_json::from_value(v["state"].clone()).map_err(|_|"invalid task state")?
    };
    let effect=if string(event,"kind")?=="reset"{json!({"effect":"wait"})}else{session.event(event)?};
    Ok(json!({"state":session,"result":effect}))
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn waits_for_decisions_and_ack(){
        let mut s=Session::new("tap".into(),true,true,0);
        s.event(&json!({"kind":"begin","seq":1})).unwrap();
        assert_eq!(s.event(&json!({"kind":"plan","seq":1,"step":{"line":"press #1","risky":false}})).unwrap()["effect"],"check_risk");
        assert_eq!(s.event(&json!({"kind":"poll","seq":1})).unwrap()["effect"],"wait");
        s.event(&json!({"kind":"done","seq":1,"value":0.0})).unwrap();
        s.event(&json!({"kind":"risk","seq":1,"value":null})).unwrap();
        let result=s.event(&json!({"kind":"poll","seq":1})).unwrap();
        assert_eq!(result["effect"],"execute");assert_eq!(result["confirm"],true);
        assert!(s.event(&json!({"kind":"begin","seq":2})).is_err());
        s.event(&json!({"kind":"ack","seq":1,"ok":true,"after":3})).unwrap();
        assert!(s.event(&json!({"kind":"begin","seq":3})).is_err());
        assert!(s.event(&json!({"kind":"begin","seq":4})).is_ok());
    }
    #[test]fn obsolete_replies_rejected(){
        let mut s=Session::new("tap".into(),true,true,0);
        s.event(&json!({"kind":"begin","seq":1})).unwrap();
        s.event(&json!({"kind":"restart","seq":2,"reason":"stale"})).unwrap();
        s.event(&json!({"kind":"begin","seq":3})).unwrap();
        assert!(s.event(&json!({"kind":"done","seq":1,"value":1})).is_err());
    }
}
