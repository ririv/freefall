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

/// Parse a JSON reply or an SSE event stream, matching the original request.
/// Other notifications and requests are never treated as tool responses.
pub fn decode_http(v:&Value)->BrainResult<Value>{
    let raw=string(v,"raw")?;
    if raw.len()>crate::stream::MAX_RESPONSE{return Err("MCP reply too large".into());}
    let id=v["id"].as_u64().ok_or("invalid request ID")?;
    if raw.trim_start().starts_with('{'){
        let reply:Value=serde_json::from_str(raw).map_err(|_|"invalid MCP JSON")?;
        return response(&json!({"id":id,"reply":reply}));
    }
    for event in crate::stream::events(raw)?{
        let reply:Value=serde_json::from_str(&event).map_err(|_|"invalid MCP SSE event")?;
        if reply["id"].as_u64()==Some(id){return response(&json!({"id":id,"reply":reply}));}
    }
    Err("MCP matching response not found".into())
}
/// Allow only the explicitly selected tool definitions into model context.
pub fn catalog(v:&Value)->BrainResult<Value>{
    let allowed=array(v,"allowed_tools")?;
    let mut seen=std::collections::BTreeSet::new();
    let mut tools=Vec::new();
    for tool in array(v,"tools")?.iter().take(500){
        let Some(name)=tool["name"].as_str() else{continue};
        if name.len()>128||!allowed.iter().any(|a|a.as_str()==Some(name))||!seen.insert(name){continue;}
        let Some(schema)=tool.get("inputSchema").filter(|s|s.is_object()&&s.to_string().len()<=16384) else{continue};
        tools.push(json!({"name":name,"description":tool["description"].as_str().unwrap_or("").chars().take(600).collect::<String>(),"inputSchema":schema}));
    }
    Ok(json!(tools))
}
pub fn validate_call(v:&Value,tools:&[Value])->BrainResult<Value>{
    let name=string(v,"name")?;
    if !tools.iter().any(|t|t["name"].as_str()==Some(name)){return Err("MCP tool is not in approved catalog".into());}
    let args=v.get("arguments").filter(|a|a.is_object()&&a.to_string().len()<=16384).ok_or("invalid MCP arguments")?;
    Ok(json!({"name":name,"arguments":args}))
}

#[cfg(test)]
mod transport_tests{
    use super::*;
    #[test]fn sse_and_catalog(){
        let raw="data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\ndata: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[]}}\n\n";
        assert_eq!(decode_http(&json!({"id":2,"raw":raw})).unwrap()["tools"],json!([]));
        assert!(decode_http(&json!({"id":3,"raw":raw})).is_err());
        let tools=catalog(&json!({"allowed_tools":["read"],"tools":[{"name":"read","inputSchema":{"type":"object"}},{"name":"delete","inputSchema":{}}]})).unwrap();
        assert_eq!(tools.as_array().unwrap().len(),1);
        assert!(validate_call(&json!({"name":"delete","arguments":{}}),tools.as_array().unwrap()).is_err());
    }
}
