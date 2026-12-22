// node render.mjs 重新绘制图谱，node render.mjs --reader 单独组装阅读器
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import {execFileSync} from 'node:child_process'
import {here,out,VERSION,W,H,BW,BH,pages,groups,panels,trail,board,single,svg,chromium,put} from './atlas.mjs'
const read=f=>fs.readFileSync(path.join(out,f),'utf8')
const names=['01-Keel-整体架构','02-接入与任务','03-推理与工具','04-记忆与观测','05-Keel-完整拼图']
const documents=pages.map(({no,name,body})=>({id:String(no),name,file:names[no],width:W,height:H,body}))
documents.push({id:'4',name:'Keel 完整拼图',file:names[4],width:BW,height:BH,body:board})
for (const q of Object.values(panels)){
  documents.push({id:q.id,name:q.title,file:q.id+'-'+q.title,width:1000,height:750,body:single(q),files:q.files,caption:q.caption})
}
for (const d of documents){
  const m=d.id.length>1
  d.svgPath=(m?'模块图/SVG/':'矢量图/')+d.file+'.svg'
  d.pngPath=(m?'模块图/PNG/':'高清图/')+d.file+'.png'
}
const temporary=fs.mkdtempSync(path.join(os.tmpdir(),'keel-architecture-'))
const css=(w,h)=>'<html lang="zh-Hans"><head><meta charset="UTF-8"><style>@page{size:'+w+'px '+h+'px;margin:0}html,body{margin:0;padding:0}svg{display:block}*{print-color-adjust:exact;-webkit-print-color-adjust:exact}</style></head><body>'
async function renderAll(){
 const browser=await chromium.launch({channel:'chrome',headless:true}),cache=new Map()
 const pageFor=async(w,h,s)=>{
  const key=w+':'+h+':'+s
  if(!cache.has(key))cache.set(key,await browser.newPage({viewport:{width:w,height:h},deviceScaleFactor:s}))
  return cache.get(key)
 }
 try{
  for (const d of documents){
   const {id,width:w,height:h,name,body}=d
   const pg=await pageFor(w,h,id.length===1?1.6:2)
   await pg.setContent(css(w,h)+svg(w,h,name,body)+'</body></html>')
   const {xml,clash,outside,shrink,total}=await pg.evaluate(async()=>{
    await document.fonts.ready
    const el=document.querySelector('svg'),shrink=[],outside=[],clash=[]
    const all=[...el.querySelectorAll('text')]
    for(const t of all) {
      if(!t.dataset.w)continue
      const k=+t.dataset.w/t.getComputedTextLength()
      if(k<1){
        if(k<.89)shrink.push([t.textContent,Math.round(k*100)])
        t.setAttribute('font-size',Math.floor(parseFloat(t.getAttribute('font-size'))*k*99.8)/100)
      }
    }
    const texts=all.map(t=>{
     const r=t.getBoundingClientRect()
     if(r.left<0||r.top<0||r.right>el.clientWidth+1||r.bottom>el.clientHeight+1)outside.push(t.textContent)
     return {l:r.left,r:r.right,t:r.top,b:r.bottom,text:t.textContent}
    })
    for(let i=0;i<texts.length;i++)for(let j=i+1;j<texts.length;j++){
      const a=texts[i],b=texts[j]
      if(Math.min(a.r,b.r)-Math.max(a.l,b.l)>1.5&&Math.min(a.b,b.b)-Math.max(a.t,b.t)>3)clash.push([a.text,b.text])
    }
    return {xml:new XMLSerializer().serializeToString(el),clash,outside,shrink,total:all.length}
   })
   console.log(id,name,total,'个文本',JSON.stringify({clash,outside,shrink}))
   put(d.svgPath,xml)
   await pg.screenshot({path:path.join(out,d.pngPath),type:'png',timeout:75000})
   if (id.length===1) {
    await pg.pdf({path:path.join(temporary,id+'.pdf'),preferCSSPageSize:true,printBackground:true,tagged:false,timeout:60000})
    if(id==='0'||id==='4'){
      const prev=await pageFor(w,h,id==='0'?.64:.26)
      await prev.setContent(css(w,h)+xml+'</body></html>')
      await prev.screenshot({path:path.join(out,id==='0'?'总览预览.png':'拼图预览.png')})
    }
   }
  }
  execFileSync('python3',[path.join(here,'拼接PDF.py'),temporary,...documents.slice(0,5).map(d=>d.name)],{stdio:'inherit'})
 }finally{await browser.close()}
}
function indexSources(){
 const filename='制图源文件/源码位置.json', git=path.resolve(here,'../../..')
 let locations={}
 if(fs.existsSync(path.join(out,filename)))locations=JSON.parse(read(filename))
 if(fs.existsSync(path.join(git,'.git'))){
  const paths=execFileSync('git',['-C',git,'ls-tree','--name-only','-r',VERSION],{encoding:'utf8'}).trim().split('\n')
  for(const f of new Set(Object.values(panels).flatMap(v=>v.files))){
   const hits=paths.filter(p=>[f,f+'.java'].includes(path.basename(p)))
   if(hits.length!==1)throw Error(f+' 找不到唯一的源码路径')
   locations[f]=hits[0]
  }
  put(filename,JSON.stringify(locations,null,2)+'\n')
 }
 return locations
}
function reader(){
 const locations=indexSources()
 if(!fs.existsSync(path.join(here,'reader.html')))return
 const docs=Object.fromEntries(documents.map(({body,...d})=>[d.id,{...d,art:read(d.svgPath)}]))
 const thumb=path.join(out,'高清图/00-入门速览.png')
 if(fs.existsSync(thumb))docs.intro={id:'intro',name:'Keel 的一次问答',file:'00-入门速览',width:1254,height:1254,src:'data:image/png;base64,'+fs.readFileSync(thumb).toString('base64')}
 const data={docs,trail,groups,version:VERSION,locations}
 const escaped=JSON.stringify(data).replaceAll('<','\\u003c')
 put('打开图谱.html',read('制图源文件/reader.html').replace('___DATA___',()=>escaped))
}
try{
 if(!process.argv.includes('--reader'))await renderAll()
 reader()
}finally{fs.rmSync(temporary,{recursive:true,force:true})}
