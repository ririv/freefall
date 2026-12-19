//! Transport-neutral MCP JSON-RPC requests. The transport must implement the
//! chosen MCP framing, initialization lifecycle, timeouts and authentication.
//! No tools are implicitly granted; callers explicitly scope permitted tools.
use crate::{BrainResult,string,array};
use serde_json::{Value,json};

pub fn request(v:&Value)->BrainResult<Value>{
    let method=string(v,"method")?;
    let params=match method{
        "initialize"=>json!({"protocolVersion":string(v,"protocol_version")?,"capabilities":{},"clientInfo":{"name":"freefall-brain","version":env!("CARGO_PKG_VERSION")}}),
        "notifications/initialized"=>return Ok(json!({"jsonrpc":"2.0","method":method})),
        "tools/list"=>match v.get("cursor").and_then(Value::as_str){Some(c)=>json!({"cursor":c}),None=>json!({})},
        "tools/call"=>{
            let name=string(v,"name")?;
            if !array(v,"allowed_tools")?.iter().any(|a|a.as_str()==Some(name)){return Err("tool not authorized".into());}
            let args=v.get("arguments").filter(|a|a.is_object()).ok_or("invalid tool arguments")?;
            json!({"name":name,"arguments":args})
        },
        _=>return Err("unsupported MCP method".into()),
    };
    let id=v["id"].as_u64().ok_or("invalid request ID")?;
    Ok(json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}))
}
pub fn response(v:&Value)->BrainResult<Value>{
    let reply=&v["reply"];
    if reply["jsonrpc"].as_str()!=Some("2.0")||v["id"].as_u64().is_none()||reply["id"]!=v["id"]{return Err("MCP reply ID mismatch".into());}
    if reply.get("error").is_some(){return Err("MCP server returned error".into());}
    let result=reply.get("result").ok_or("missing MCP result")?;
    if result["isError"].as_bool()==Some(true){return Err("MCP tool returned error".into());}
    Ok(result.clone())
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn allowlist(){
        let mut v=json!({"method":"tools/call","id":1,"name":"read","arguments":{},"allowed_tools":["read"]});
        assert!(request(&v).is_ok());v["name"]=json!("delete");assert!(request(&v).is_err());
    }
}
