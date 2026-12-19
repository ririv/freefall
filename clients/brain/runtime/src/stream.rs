//! Bounded Server-Sent Events decoder used by model and MCP transports.
use crate::BrainResult;
use serde_json::{Value,json};
pub const MAX_RESPONSE:usize=1_048_576;
pub fn events(raw:&str)->BrainResult<Vec<String>>{
    if raw.len()>MAX_RESPONSE{return Err("stream response too large".into());}
    let mut result=Vec::new();let mut data=Vec::new();
    for line in raw.lines(){
        let line=line.trim_end_matches('\r');
        if line.is_empty(){
            if !data.is_empty(){result.push(data.join("\n"));data.clear();}
        }else if let Some(value)=line.strip_prefix("data:"){
            data.push(value.strip_prefix(' ').unwrap_or(value));
        }
    }
    if !data.is_empty(){result.push(data.join("\n"));}
    Ok(result)
}
/// Accumulate a single response without executing partial model commands.
/// A terminal [DONE] or a stop finish_reason is mandatory.
pub fn chat(raw:&str)->BrainResult<Value>{
    let mut text=String::new();let mut finished=false;
    for event in events(raw)?{
        if event=="[DONE]"{finished=true;break;}
        let chunk:Value=serde_json::from_str(&event).map_err(|_|"invalid model SSE event")?;
        if chunk.get("error").is_some(){return Err("model stream error".into());}
        let Some(choice)=chunk.pointer("/choices/0") else{continue};
        if let Some(part)=choice.pointer("/delta/content").and_then(Value::as_str){text.push_str(part);}
        if text.len()>64*1024{return Err("model output too large".into());}
        if let Some(reason)=choice["finish_reason"].as_str(){
            if reason!="stop"{return Err("incomplete model output".into());}
            finished=true;
        }
    }
    if !finished||text.is_empty(){return Err("incomplete model stream".into());}
    Ok(json!({"choices":[{"message":{"content":text}}]}))
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn complete_only(){
        let first="data: {\"choices\":[{\"delta\":{\"content\":\"hello\"},\"finish_reason\":null}]}\n\n";
        assert!(chat(first).is_err());
        assert_eq!(chat(&(first.to_owned()+"data: [DONE]\n\n")).unwrap()["choices"][0]["message"]["content"],"hello");
    }
}
