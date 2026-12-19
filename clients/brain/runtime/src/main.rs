//! Local stdio bridge for desktop host adapters; one JSON request per line,
//! one response per line. This is not a network-exposed server.
use std::io::{self,BufRead,Write};
use serde_json::{Value,json};
fn main()->io::Result<()>{
    let stdin=io::stdin();let mut stdout=io::BufWriter::new(io::stdout().lock());
    for line in stdin.lock().lines(){
        let line=line?;
        let result=if line.len()>20*1024*1024{Err("request too large".into())}
        else{serde_json::from_str::<Value>(&line).map_err(|_|"invalid Brain request".into()).and_then(|v|freefall_brain_runtime::invoke(&v))};
        let response=match result{Ok(v)=>json!({"ok":true,"value":v}),Err(e)=>json!({"ok":false,"error":e})};
        writeln!(stdout,"{response}")?;stdout.flush()?;
    }
    Ok(())
}
