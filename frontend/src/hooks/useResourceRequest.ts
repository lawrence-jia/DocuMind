import { useEffect, useMemo, useRef } from "react";
/** Lists share one rule: only the latest request may update this mounted view. */
export function useResourceRequest() {
  const version=useRef(0),mounted=useRef(true);
  useEffect(()=>{mounted.current=true;return()=>{mounted.current=false;++version.current;};},[]);
  return useMemo(()=>({begin:()=>++version.current,current:(ticket:number)=>mounted.current&&ticket===version.current}),[]);
}
