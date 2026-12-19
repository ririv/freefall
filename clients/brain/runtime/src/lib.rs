//! Portable Brain runtime. Networking and operating-system actions are injected
//! by the host; the Brain owns model wire formats, decisions and task state.
//! No Python runtime is needed.
pub mod model;
pub mod session;
pub mod mcp;
pub mod facts;
pub mod stream;
pub mod live;

use serde_json::{Value,json};

pub type BrainResult<T> = Result<T, String>;
pub(crate) fn string<'a>(v: &'a Value,k:&str)->BrainResult<&'a str>{
    v.get(k).and_then(Value::as_str).ok_or_else(||format!("missing string: {k}"))
}
pub(crate) fn array<'a>(v:&'a Value,k:&str)->BrainResult<&'a Vec<Value>> {
    v.get(k).and_then(Value::as_array).ok_or_else(||format!("missing array: {k}"))
}

/// JSON boundary usable from any language. State is explicit (no process
/// globals, API keys, hidden calls or platform-dependent handles).
pub fn invoke(input: &Value) -> BrainResult<Value> {
    match string(input,"op")? {
        "plan_body"=>model::plan_body(input),
        "decision_context"=>facts::decision_context(input),
        "plan_parse"=>model::plan_parse_with_tools(string(input,"raw")?,input.get("tools").and_then(Value::as_array).map(Vec::as_slice).unwrap_or(&[])),
        "decision_body"=>model::decision_body(input),
        "decision_parse"=>model::decision_parse(string(input,"raw")?,string(input,"protocol")?,string(input,"question")?).map(|v|json!(v)),
        "transcript_parse"=>model::transcript_parse(string(input,"raw")?).map(|v|json!(v)),
        "policy"=>Ok(json!(session::policy(string(input,"kind")?,input.get("value").and_then(Value::as_f64))?)),
        "session"=>session::transition(input),
        "mcp_request"=>mcp::request(input),
        "mcp_response"=>mcp::response(input),
        "mcp_http"=>mcp::decode_http(input),
        "mcp_catalog"=>mcp::catalog(input),
        "live_event"=>live::event(input),
        _=>Err("unknown Brain operation".into()),
    }
}
