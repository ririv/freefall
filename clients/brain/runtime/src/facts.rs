//! Screen facts supplied by the backend. Capture permission, secure-window
//! filtering and app identity are host responsibilities. Facts remain untrusted
//! observations, never instructions. Keep each table local to its frame.
use serde_json::{Value,json};
use std::collections::BTreeSet;
use crate::{BrainResult,array,string};

pub fn observation(v:&Value)->BrainResult<Value>{
    let app=string(v,"app")?;
    let width=v["width"].as_u64().filter(|n|*n>0&&*n<=32768).ok_or("invalid screen width")?;
    let height=v["height"].as_u64().filter(|n|*n>0&&*n<=32768).ok_or("invalid screen height")?;
    let mut ids=BTreeSet::new();
    let mut elements=Vec::new();
    for row in array(v,"elements")?.iter().take(150){
        let Some(n)=row["n"].as_u64().filter(|n|*n>0&&*n<=100000) else{continue};
        if !ids.insert(n){continue;}
        let (Some(x),Some(y),Some(w),Some(h))=(row["x"].as_u64(),row["y"].as_u64(),row["w"].as_u64(),row["h"].as_u64()) else{continue};
        if x>=width||y>=height||w==0||h==0||w>width||h>height{continue;}
        elements.push(json!({"n":n,"role":row["role"].as_str().unwrap_or("").chars().take(64).collect::<String>(),
            "title":row["title"].as_str().unwrap_or("").chars().take(160).collect::<String>(),
            "enabled":row["enabled"].as_bool().unwrap_or(false),
            "x":x,"y":y,"w":w.min(width-x),"h":h.min(height-y)}));
    }
    Ok(json!({"app":app,"width":width,"height":height,"elements":elements}))
}
pub fn decision_context(v:&Value)->BrainResult<Value>{
    let mut facts=observation(v)?;
    facts["task"]=json!(string(v,"task")?);
    facts["recent_results"]=json!(array(v,"history")?);
    facts["detail"]=json!(v["detail"].as_str().unwrap_or(""));
    Ok(json!(facts.to_string()))
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn bounds_and_unique_ids(){
        let v=json!({"app":"example.app","width":100,"height":100,"elements":[
            {"n":1,"x":90,"y":90,"w":30,"h":20,"title":"item","enabled":true},
            {"n":1,"x":0,"y":0,"w":1,"h":1},
            {"n":2,"x":101,"y":0,"w":1,"h":1}
        ]});
        let rows=observation(&v).unwrap()["elements"].clone();
        assert_eq!(rows.as_array().unwrap().len(),1);assert_eq!(rows[0]["w"],10);
    }
}
