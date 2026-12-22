// 检查独立文件、全部浏览路径及离线渲染。在 Keel 仓库中同时核对源码链接。
import {chromium,out,here,panels,trail} from './atlas.mjs'
import path from 'node:path'
import fs from 'node:fs'
import {pathToFileURL} from 'node:url'
import assert from 'node:assert/strict'
import {execFileSync} from 'node:child_process'
const base=pathToFileURL(out+'/打开图谱.html').href
const browser=await chromium.launch({channel:'chrome',headless:true})
const errors=[],net=[]
try{
 const p=await browser.newPage({viewport:{width:1400,height:890}})
 p.on('pageerror',e=>errors.push(e.message))
 p.on('request',r=>{if(/^https?:/.test(r.url()))net.push(r.url())})
 p.setDefaultTimeout(4200)
 await p.goto(base+'#0')
 const waitRoute=async name=>{
  await p.waitForFunction(n=>location.hash==='#'+n&&doc?.id===(n.startsWith('step')?trail[Number(n.slice(4))-1][0]:n.split('-')[0])&&document.title.startsWith(doc.name),name)
 }
 const go=async n=>{await p.goto(base+'#'+n);await waitRoute(n)}
 const click=async (sel,n)=>{await p.locator(sel).first().click();await waitRoute(n)}
 const back=async n=>{await p.keyboard.press('Escape');await waitRoute(n)}
 await waitRoute('0')
 assert.equal(await p.locator('#paper .pick').count(),13)
 await click('#paper [data-page="2"]','2')
 await back('0')
 const hit=new Set()
 for(let i=1;i<=3;i++){
  await go(String(i))
  assert.equal(await p.locator('#paper [data-panel]').count(),6)
  for(const id of Object.keys(panels).filter(k=>k[0]===String(i))){
   await click('#paper [data-panel="'+id+'"]',id)
   assert.equal(await p.locator('#guide h1').textContent(),panels[id].title)
   const links=await p.locator('.sources a').evaluateAll(els=>els.map(a=>a.href))
   for (const file of links) {
    if(fs.existsSync(path.resolve(here,'../../../keel-server')))assert(fs.existsSync(new URL(file)),file)
    hit.add(file)
   }
   await back(String(i))
  }
 }
 assert.equal(hit.size,45)
 console.log('18 个小模块均可展开和返回，45 个本地源码路径通过核对')
 await go('4')
 const count=async n=>assert.equal(await p.locator('#paper [data-panel]:visible').count(),n)
 await count(18)
 await p.locator('#assemble').click();await count(6)
 await p.locator('#paper [data-cluster="2"] .cover').click();await count(12)
 await p.locator('#assemble').click();await count(18)
 await click('#paper [data-panel="3E"]','3E-4')
 await back('4')
 await click('#paper [data-step="4"]','step5')
 await p.keyboard.press('ArrowRight');await waitRoute('step6')
 await back('0')
 await click('#start','step1')
 for(let n=1;n<=8;n++){
   await waitRoute('step'+n)
   assert.equal(await p.locator('#guide h1').textContent(),trail[n-1][1])
   await click('#guide .navline .action',n===8?'0':'step'+(n+1))
 }
 await click('#paper [data-detail="1D"]','step2')
 await back('0')
 const scale=async()=>await p.locator('#paper').evaluate(el=>el.clientWidth)
 const normal=await scale()
 await p.locator('[data-zoom="1"]').click();assert(await scale()>normal)
 await p.locator('#whole').click();assert(await scale()<normal)
 await p.locator('#wide').click();assert.equal(await scale(),normal)
 const [dl]=await Promise.all([p.waitForEvent('download'),p.locator('#dl').click()])
 assert(dl.suggestedFilename().endsWith('.svg'))
 await go('intro');assert(await p.locator('#paper img').evaluate(async el=>{await el.decode();return el.naturalWidth>1000}))
 console.log('拼装、八步导读、跳转、缩放、SVG 下载、入门速览均正常')
 for(const [width,height] of [[320,700],[375,812],[390,844],[768,1024],[920,750],[1366,768],[1680,1050]]){
   await p.setViewportSize({width,height})
   for(const mode of ['0','1','2C','4','step7']){
    await go(mode)
    const over=await p.evaluate(async()=>{
      await new Promise(r=>requestAnimationFrame(()=>requestAnimationFrame(r)))
      const nodes=['body','header','nav','aside','.bar','#viewport']
      return nodes.map(n=>[n,document.querySelector(n)]).map(([n,t])=>[n,t.scrollWidth-t.clientWidth]).filter(([,v])=>v>2)
    })
    assert.deepEqual(over,[],String(width)+' #'+mode+' '+JSON.stringify(over))
   }
 }
 console.log('7 种窗口宽度均未出现非预期的水平溢出')
 assert.deepEqual(errors,[]);assert.deepEqual(net,[])
 console.log('无脚本错误，未发起外部网络请求')
}finally{await browser.close()}
execFileSync('python3',['-c',[
"from pathlib import Path",
"from pypdf import PdfReader",
"import xml.etree.ElementTree as ET,struct",
"for name,count in [('Keel-架构图谱.pdf',4),('Keel-完整拼图.pdf',1)]:",
"    doc=PdfReader(name)",
"    assert len(doc.pages)==len(doc.outline)==count",
"    for p in doc.pages: assert 'Keel' in p.extract_text()",
"for folder,num,size in [('高清图',6,(3200,4000)),('模块图/PNG',18,(2000,1500))]:",
"    files=list(Path(folder).glob('*.png'))",
"    assert len(files)==num",
"    for f in files:",
"        dims=struct.unpack('>II',f.read_bytes()[16:24])",
"        if f.name.startswith('00-'): assert min(dims)>1000",
"        elif f.name.startswith('05-'): assert dims==(9600,5264)",
"        else: assert dims==size",
"for folder,num in [('矢量图',5),('模块图/SVG',18)]:",
"    files=list(Path(folder).glob('*.svg'))",
"    assert len(files)==num",
"    for f in files: assert ET.parse(f).getroot().tag.endswith('svg')",
"print('2 份 PDF 页数和书签、24 幅 PNG 尺寸、23 幅 SVG 结构检查通过')"].join('\n')],{cwd:out,stdio:'inherit'})
