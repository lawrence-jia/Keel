// Keel 架构图谱 · SVG 绘制与拼装。所有坐标均为逻辑像素。
import {createRequire} from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import {fileURLToPath} from 'node:url'
const here=path.dirname(fileURLToPath(import.meta.url)),out=path.dirname(here)
const hereRequire=createRequire(import.meta.url)
let chromium
try {({chromium}=hereRequire('playwright-core'))}
catch {({chromium}=createRequire(path.resolve(here,'../../../frontend/package.json'))('playwright-core'))}
const put=(file,content)=>fs.writeFileSync(path.join(out,file),content)
const VERSION='5ea3134', W=2000,H=2500,M=950,N=675
for(const dir of ['高清图','矢量图','模块图/PNG','模块图/SVG'])fs.mkdirSync(path.join(out,dir),{recursive:true})
const P={
 b:['#eef5fb','#69849b','#304f68','#e1edf7'],
 y:['#fff8eb','#b38d51','#855a20','#f9ecd1'],
 g:['#eff8f2','#739584','#365f51','#e4f1e9'],
 r:['#fff1f0','#b57474','#923f40','#f7dfde'],
 v:['#f5f2fc','#9382ac','#594c78','#ece6f9'],
 n:['#f9f9f8','#797d80','#292f34','#f1f1ef'],
 w:['#ffffff','#9ca3a4','#23282a','#fcfcfc'],
 k:['#f9faf9','#313738','#14191b','#f2f3f3']
}
const ink='#151819', muted='#44535c', line='#8e9798'
const val=(c,i=1)=>P[c]?.[i]||c, colors=Object.keys(P)
const esc=x=>String(x).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;')
const round=n=>+n.toFixed(2)
let buf=[],seed=213
function rand(){seed=seed*16807%2147483647;return seed/2147483647-.5}
function raw(str){buf.push(str)}
function draw(fn){const old=buf;buf=[];fn();const g=buf.join('');buf=old;return g}
function save(x,y,fn,s=1,attr=''){raw('<g transform="translate('+x+' '+y+') scale('+s+')" '+attr+'>');fn();raw('</g>')}
function txt(x,y,t,z=21,w=480,c=ink,a='start',limit=0,font=''){raw('<text x="'+x+'" y="'+y+'" font-size="'+z+'" font-weight="'+w+'" fill="'+val(c,2)+'" text-anchor="'+a+'"'+(limit?' data-w="'+limit+'"':'')+(font?' style="font-family:'+font+'"':'')+'>'+esc(t)+'</text>')}
function mid(x,y,t,z=21,w=530,c=ink,limit=0){txt(x,y,t,z,w,c,'middle',limit)}
function end(x,y,t,z=20,w=480,c=muted,limit=0){txt(x,y,t,z,w,c,'end',limit)}
function lines(x,y,arr,z=21,lh=32,c=ink,w=470,limit=0){arr.forEach((t,i)=>txt(x,y+i*lh,t,z,w,c,'start',limit))}
function rect(x,y,w,h,f='none',s=line,l=1.5,r=0,dash=''){raw('<rect x="'+x+'" y="'+y+'" width="'+w+'" height="'+h+'" rx="'+r+'" stroke="'+s+'" stroke-width="'+l+'" fill="'+f+'" '+(dash?'stroke-dasharray="'+dash+'"':'')+'/>')}
function pathD(d,c='n',sw=1.9,dash='',fill='none'){raw('<path d="'+d+'" stroke="'+val(c)+'" stroke-width="'+sw+'" fill="'+fill+'" '+(dash?'stroke-dasharray="'+dash+'"':'')+'/>')}
function rule(x,y,u,v,c=line,sw=1.45,dash=''){pathD('M '+x+' '+y+' L '+u+' '+v,c,sw,dash)}
function circle(x,y,r,f='white',c='k',sw=1.8){raw('<circle cx="'+x+'" cy="'+y+'" r="'+r+'" fill="'+f+'" stroke="'+val(c)+'" stroke-width="'+sw+'"/>')}
function mark(x,y,t,c='k',r=16){circle(x,y,r,'#fff',c,2.1);mid(x,y+Math.round(r*.44),t,r*1.25,700,c,r*1.81)}
function underline(x,y,len,c='k',sw=2.1){pathD('M'+x+' '+y+' Q '+(x+len*.52)+' '+(y-2.3)+' '+(x+len)+' '+(y+.55),c,sw)}
function pen(x,y,w,h,f='none',s='n',l=1.5,dash=''){
 const t=()=>round(rand()*1.9), X=x+w,Y=y+h
 pathD('M'+x+' '+(y+t())+' L'+(X+t())+' '+y+' L'+(X+t())+' '+(Y+t())+' L'+(x+t())+' '+Y+' Z',s,l,dash,f)
}
function box(x,y,w,h,c='n',r=6,dash='',sw=1.8){
 const f='url(#grad'+c+')'
 if(!r)pen(x,y,w,h,f,c,sw,dash)
 else rect(x,y,w,h,f,val(c),sw,r,dash)
}
function arrow(points,c='b',dash='',sw=2.45,both=false){
 let d=typeof points==='string'?points:points.map(([x,y],i)=>(i?'L':'M')+x+' '+y).join(' ')
 raw('<path d="'+d+'" fill="none" stroke="'+val(c)+'" stroke-width="'+sw+'" '+(dash?'stroke-dasharray="'+dash+'"':'')+' marker-end="url(#arr'+c+')" '+(both?'marker-start="url(#arr'+c+')"':'')+'/>')
}
const ar=(x,y,u,v,c='b',dash='',sw=2.45,both=false)=>arrow([[x,y],[u,v]],c,dash,sw,both)
function tag(x,y,t,c='b',z=19,max=220){mid(x,y,t,z,560,c,max)}
function node(x,y,w,h,title,sub='',c='b',r=7,z=23,sz=19.5,dash=''){
 box(x,y,w,h,c,r,dash)
 const ss=Array.isArray(sub)?sub:(sub?[sub]:[])
 const gap=sz*1.37,Y=y+h/2-(gap*ss.length)/2
 mid(x+w/2,Y+z*.355,title,z,650,ink,w-15)
 ss.forEach((t,i)=>mid(x+w/2,Y+gap*(i+1)+sz*.355,t,sz,460,'#283338',w-14))
}
function card(x,y,w,h,title,body,c='n',r=7,z=21,lh=30){
 box(x,y,w,h,c,r);txt(x+18,y+35,title,23.5,660,ink,'start',w-34)
 lines(x+18,y+71,body,z,lh,ink,450,w-34)
}
function flow(x,y,w,h,items,gap=36,color='b',z=22,sz=19){
 const width=(w-gap*(items.length-1))/items.length
 items.forEach(([a,b='',c='b'],i)=>{
   let u=round(x+i*(gap+width))
   node(u,y,round(width),h,a,b,c,6,z,sz)
   if(i<items.length-1)ar(round(u+width)+2,y+h/2,round(u+width+gap-4),y+h/2,color)
 })
}
function drum(x,y,w,h,title,sub='',c='g',z=22){
 const X=x+w,Y=y+h,r=13,q=w/2
 pathD('M'+x+' '+(y+r)+' a'+q+' '+r+' 0 0 1 '+w+' 0 V'+(Y-r)+' a'+q+' '+r+' 0 0 1 -'+w+' 0 Z',c,1.9,'','url(#grad'+c+')')
 pathD('M'+x+' '+(y+r)+' a'+q+' '+r+' 0 0 0 '+w+' 0',c,1.7)
 mid(x+q,y+h/2+(sub?-1:12),title,z,640,ink,w-18)
 if(sub)mid(x+q,y+h/2+26,sub,19,480,'#263237',w-18)
}
function strip(x,y,w,h,t,c='b',z=20.5){box(x,y,w,h,c,3,'',1.3);mid(x+w/2,y+h/2+z*.35,t,z,550,c,w-26)}
function bullets(x,y,items,w,z=21.5,lh=34,c='k'){
 items.forEach((t,i)=>{circle(x+5,y+i*lh-z*.32,3.25,val(c,2),'none',0);txt(x+21,y+i*lh,t,z,460,ink,'start',w-24)})
}
function table(x,y,widths,rows,rh=52,z=20.5,tone='n',special={}){
 const w=widths.reduce((a,b)=>a+b),h=rh*rows.length
 rect(x,y,w,rh,P[tone][3],'none');rect(x,y,w,h,'none','#7e888a',1.55)
 let l=x;for(let j=0;j<widths.length;j++){if(j)rule(l,y,l,y+h,'#8b9597',1.2);l+=widths[j]}
 rows.forEach((row,i)=>{
  const v=y+rh*i;if(i)rule(x,v,x+w,v,'#939c9e',1.1)
  let u=x;row.forEach((t,j)=>{txt(u+13,v+rh/2+z*.355,t,z,i?(j===0?570:450):650,special[i]&&j===0?special[i]:ink,'start',widths[j]-23);u+=widths[j]})
 })
}
function defs(){return '<defs><style>text{font-family:"Helvetica Neue","PingFang SC","Microsoft YaHei","Noto Sans CJK SC","Source Han Sans SC",Arial,sans-serif}path,line,rect{stroke-linejoin:round;stroke-linecap:round}svg{shape-rendering:geometricPrecision;text-rendering:geometricPrecision}</style>'+colors.map(c=>'<linearGradient id="grad'+c+'" x1="0%" y1="0%" x2="100%" y2="85%"><stop offset="0" stop-color="'+P[c][0]+'"/><stop offset=".65" stop-color="'+P[c][0]+'"/><stop offset="1" stop-color="'+P[c][3]+'"/></linearGradient><marker id="arr'+c+'" viewBox="0 0 12 12" refX="10.6" refY="6" markerUnits="userSpaceOnUse" markerWidth="15" markerHeight="15" orient="auto-start-reverse"><path d="M1 1.6 L10.4 6 L1 10.4" fill="none" stroke="'+P[c][1]+'" stroke-width="1.7"/></marker>').join('')+'</defs>'}
function svg(w,h,title,body){return '<svg xmlns="http://www.w3.org/2000/svg" width="'+w+'" height="'+h+'" viewBox="0 0 '+w+' '+h+'" role="img" aria-label="'+esc(title)+'"><title>'+esc(title)+'</title>'+defs()+'<rect width="'+w+'" height="'+h+'" fill="white"/>'+body+'</svg>'}
function sec(x,y,id,title,sub='',color='k',width=M){
 mark(x+18,y+19,id,color,16.6)
 txt(x+49,y+29,title,28,680,ink,'start',width-60)
 const len=[...title].reduce((v,l)=>v+(/[^\x00-\xff]/.test(l)?28:l===' '?8:15.6),1)
 underline(x+47,y+40,len,'k',1.95)
 if(sub)end(x+width-3,y+29,sub,18.3,530,'#4d6171',width-len-81)
}
const panels={},pages=[]
function module(id,title,sub,tone,caption,files,art){
 const inner=draw(()=>{sec(0,0,id[1],title,sub);pen(0,54,M,616,'#fff',tone,1.7);art()})
 panels[id]={id,title,sub,tone,caption,files:files.split(' '),inner}
}
function title(x,y,t,c='k',z=23,w=900){txt(x,y,t,z,670,c,'start',w)}
function note(x,y,t,w=896,z=20.5,c=muted){txt(x,y,t,z,460,c,'start',w)}
function header(no,name,question){
 const span=[...name].reduce((a,t)=>a+(/[^\x00-\xff]/.test(t)?44:t===' '?12:23.6),0)
 txt(34,69,name,44,720,ink,'start',1250)
 underline(33,87,span+5,'k',3.1);underline(52,94,span*.43,'y',2.4)
 txt(36,137,question,25,470,ink,'start',1300)
 rect(1340,21,503,114,'white','#bdc3c3',1.35,12)
 ;[['b','主流程'],['g','读取或提交'],['y','分支或循环'],['r','失效或取消'],['n','可选或异步','7 6']].forEach(([c,t,d],i)=>{
  let x=1363+(i%2)*228,y=40+38*Math.floor(i/2)
  ar(x,y,x+41,y,c,d);txt(x+55,y+7,t,19,510,ink)
 })
 raw('<ellipse cx="1921" cy="56" rx="43" ry="31" transform="rotate(-6 1921 56)" fill="none" stroke="#212526" stroke-width="2.3"/>')
 mid(1921,65,(no+1)+'/4',24,640,ink,66)
}
function footer(s){
 rule(35,2442,1965,2442,'#9aa5a6',1.3)
 txt(36,2480,s,20,500,'#3d4c54','start',1480)
 end(1963,2480,'Keel    /    '+VERSION,20,550,'#455660')
}
function sheet(no,name,q,labels,foot){
 const ids=Object.keys(panels).filter(k=>+k[0]===no)
 const body=draw(()=>{
  header(no,'模块 '+no+'　'+name,q)
  for(let i=0;i<6;i++){
   let x=35+328*i
   box(x,183,289,91,panels[ids[i]].tone,5)
   mark(x+31,228,ids[i][1],panels[ids[i]].tone,15.5)
   mid(x+163,222,labels[i][0],23,650,ink,225)
   mid(x+163,252,labels[i][1],18.7,470,'#36464f',224)
   if(i!==5)ar(x+292,228,x+323,228,'b')
  }
  ids.forEach((id,i)=>save(35+i%2*980,311+Math.floor(i/2)*713,()=>raw(panels[id].inner),1,'data-panel="'+id+'"'))
  footer(foot)
 })
 pages[no]={no,name,q,ids,body}
}
const X=26,R=924,L=898
// 第一组 • 接入与任务
module('1A','业务系统怎样接入 Keel','RegistrationController','b',
 '业务后端从登录态取得 userId，先确认用户有权查库存。Keel 校验调用方的部门令牌与 Agent 归属。两层授权各有职责。','RegistrationController ServiceAccess AgentRegistry',()=>{
 title(26,100,'首次接入','b')
 flow(X,124,L,89,[['管理员','签发部门令牌','n'],['部门服务','需有注册权限','b'],['注册 Agent','POST /agents','b'],['保存标识','agentId','g']],38)
 arrow([[810,215],[810,239],[244,239],[244,262]],'g')
 card(X,266,435,159,'注册时保存什么',['部门、Agent ID、名称与描述。','远程 Hook 可填写稳定服务地址。','注册时不会调用模型。'],'n',3,20.5,30)
 card(480,266,444,159,'运行时才决定什么',['系统指令、工具清单、模型路径。','每轮重新发现业务实现。','没有 Hook 时走默认流程。'],'y',3,20.5,30)
 title(26,472,'后续每次请求','b')
 flow(X,495,L,75,[['终端用户','企业登录态','n'],['业务后端','用户认证与业务授权'],['Keel','令牌与部门校验','g']],52)
 strip(X,596,L,49,'接口路径均省略 /api/keel 前缀。部门传入 userId，Keel 据此定位数据。','b',20)
})
module('1B','一次问答用到哪些标识','KeelClient  ·  QueryServer','b',
 '会话可以持续多轮。每一次新的提问对应一个 Run。为同一个逻辑请求重试时沿用 requestId，主动再问一次时换新值。','KeelClient keel.proto SessionController QueryServer AgentController',()=>{
 flow(X,83,L,87,[['创建会话','CreateSession'],['取得 sessionId','多轮复用','g'],['发送问题','Query / HTTP SSE']],54)
 title(26,215,'示例请求','k')
 note(168,215,'“上海仓有货吗？一件寄到杭州运费多少？”',751,21.5)
 table(26,240,[193,220,485],[
  ['字段','示例值','用途'],
  ['userId','u_17','业务后端从登录态取得的用户标识'],
  ['agentId','agt_shop','指定本部门的购物助手'],
  ['sessionId','ses_08','定位这段对话的短期历史'],
  ['query','库存与运费问题','本轮提问。HTTP 请求体用 question'],
  ['requestId','req_42','同一提交的重试标识，gRPC 用元数据传递']
 ],52,20.7,'b')
 strip(X,588,L,57,'受理后获得 runId，可用于取消任务。执行开始后，traceId 用于追踪。','g',20.5)
})
module('1C','重复提交会再调用模型吗','AgentStreamService.begin','y',
 '网络中断后先沿用上次的请求标识、问题和会话。已结束的请求只重放原结果。在途请求返回冲突，同一标识换问题也会被拒绝。','AgentStreamService SessionMemory runtime.sql',()=>{
 note(X,98,'先锁定会话，再按用户、Agent 和 requestId 查找运行记录。',896,22)
 node(26,138,190,82,'提交请求','带 requestId','b')
 node(279,138,246,82,'是否有同 ID 记录','核对请求指纹','y')
 ar(219,179,275,179)
 const r=[[126,'已结束且一致','重放已有结果','g'],[257,'仍在执行或内容不同','返回冲突 · 409','r'],[388,'新请求且会话空闲','创建本轮记录','b']]
 r.forEach(([y,a,b,c])=>node(633,y,291,98,a,b,c,5,21.5,21))
 ar(527,175,628,175,'g')
 arrow([[404,222],[404,306],[629,306]],'r')
 arrow([[313,222],[313,257],[115,257],[115,437],[629,437]],'b')
 tag(539,289,'已有记录','r');tag(366,419,'还没有这条记录','b')
 note(143,354,'首次提交',210,19,'#546370')
 rule(26,513,924,513)
 bullets(28,554,['同一会话同一时间只能有一个在途任务。不同会话可以同时执行。','新请求若遇到会话正忙，也会返回冲突。','结束后重放成功、失败或取消结果，均不重复调用业务工具。'],891,21.2,37)
})
module('1D','先受理，再开始执行','RunQueue  ·  Run','b',
 'Keel 在数据库短事务内登记本轮并提交给本机线程池。工作线程必须等受理事务提交才能开始。池满时本次落库一并回滚。','RunQueue AgentStreamService application.properties',()=>{
 pen(26,82,898,172,'#fbfcfd','b',1.7,'8 6')
 title(45,120,'受理事务','b')
 flow(45,141,859,85,[['锁定会话','检查请求标识'],['登记本轮','问题与回答占位'],['提交线程池','先占用名额','y'],['提交事务','激活 Run','g']],32,'b',21.5,19)
 arrow([[808,229],[808,305],[671,305]],'g')
 node(341,270,325,72,'accepted','立即取得 runId，可取消','g')
 ar(338,305,277,305,'b')
 node(27,270,245,72,'等待或开始执行','','b')
 title(26,395,'每个实例的默认容量','k')
 end(924,395,'运行线程池在进程内，队列不持久化',19.5,490,muted)
 flow(X,420,L,82,[['预热 16 个线程','优先复用空闲线程'],['扩至 32 个线程','工作线程忙时扩容'],['最多排队 32 个','达到并发上限后排队','y']],45)
 arrow([[776,505],[776,535],[629,535]],'r')
 node(26,523,599,67,'容量耗尽 · HTTP 429 / RESOURCE_EXHAUSTED','','r',5,21)
 note(26,633,'受理失败会释放名额并回滚消息。容量恢复后，可用原 requestId 重试。',898,20.8)
})
module('1E','运行状态与取消时机','TaskController  ·  cancel','b',
 '排队和执行中在数据库里都叫 RUNNING。控制台根据 trace_id 是否为空区分它们。取消以数据库里的状态更新为准，已结束的任务不会被改写。','TaskController AgentStreamService KeelClient',()=>{
 note(X,98,'控制台展示的状态',700,22,ink)
 node(26,145,245,99,'排队中','QUEUED','y')
 node(355,145,250,99,'执行中','RUNNING','b')
 ar(274,194,349,194);tag(312,176,'meta','b',18.5)
 node(704,104,220,77,'已成功','SUCCESS','g')
 node(704,216,220,77,'已失败','FAILED','r')
 arrow([[608,178],[654,178],[654,142],[699,142]],'g')
 arrow([[608,209],[654,209],[654,254],[699,254]],'r')
 node(355,316,250,77,'已取消','CANCELLED','r')
 arrow([[149,247],[149,354],[349,354]],'r')
 ar(480,248,480,311,'r')
 tag(244,337,'移出队列','r',19);tag(539,286,'请求中断','r',19)
 note(641,335,'取消与成功提交竞争时，',277,19.5)
 note(641,366,'先写入终态的一方生效。',277,19.5)
 strip(X,419,L,58,'排队与执行的数据库状态均为 RUNNING。开始执行时才写入 trace_id。','n',20.4)
 bullets(28,524,['SDK 调用 cancel(runId)，控制台可在试调页或任务监控中取消。','断开订阅只会停止接收事件。远程工具已产生的副作用仍可能保留。','基座没有整轮固定时限。进程异常退出后，由业务方判断是否取消。'],894,20.8,44)
})
module('1F','怎样确认回答已经生效','SSE  ·  QueryEvent','g',
 '把 preview 当作草稿。收到 message 后用完整正文替换草稿，等 finish 确认成功。使用自有模型或注册了 afterLLM、finalizeAnswer、beforeMemoryWrite 中任一项时，不发送预览。','AgentStreamService ChatStream stream.ts',()=>{
 title(26,99,'新请求的事件时序','b')
 const xs=[90,230,379,535,706,863],k=['accepted','meta','progress','preview','message','finish'],u=['已受理','开始执行','阶段更新','增量草稿','完整正文','成功确认']
 ar(37,156,917,156,'n','',1.8)
 xs.forEach((x,i)=>{let c=i>3?'g':i===3?'y':'b';circle(x,156,8,val(c),'white',1.6);mid(x,139,k[i],20,650,c);mid(x,196,u[i],19.8,540,ink)})
 pathD('M473 220 v11 h125 v-11','y',1.8)
 tag(535,259,'可选，可多次到达','y',18)
 rule(638,109,638,258,'g',2,'6 5');tag(763,250,'事务提交成功后','g',19)
 table(X,284,[212,686],[
  ['收到的事件','客户端应当怎么做'],
  ['progress','更新运行阶段。进入下一步时清除上一步草稿。'],
  ['preview','按 sequence 追加文字，不写入正式回答。'],
  ['message','用整段正文替换预览，避免重复显示。'],
  ['error 或 cancel','丢弃草稿，保留任务 ID 供查询。']
 ],54,20.7,'g',{2:'y',3:'g',4:'r'})
 strip(X,581,L,63,'同一请求重放从 meta 开始，直接返回终态结果，跳过预览。','g',21)
})
sheet(1,'接入与任务管理','业务后端发送问题后，Keel 怎么防止重复执行，又如何让用户在排队时就能取消？',[
 ['注册 Agent','取得 agentId'],['创建会话','取得 sessionId'],['校验提交','核对 requestId'],['受理任务','返回 runId'],['开始执行','分配 traceId'],['确认结果','读取终态']
],'读图提示　一个会话可有多轮问答，每轮新问题创建一个 Run。图 E 的排队状态由控制台推导。')
// 第二组 • 推理与工具
module('2A','Keel 怎样找到业务代码','HookFinder  ·  KeelHooks','b',
 'Hook 是业务代码插入运行流程的位置。比如每轮开始时，业务方通过 onRunStart 决定是否向模型开放库存和运费工具。','HookFinder HookProxyFactory KeelHooks HookInvoker',()=>{
 node(301,81,348,75,'读取 Agent 注册信息','有没有配置 hookAddress？','b')
 arrow([[406,158],[406,186],[230,186],[230,221]],'b')
 arrow([[548,158],[548,186],[707,186],[707,221]],'y')
 tag(314,177,'未配置','b');tag(628,177,'已配置','y')
 node(26,226,412,91,'同一 JVM 内查找','按 agentId 查 Spring Bean 或 SPI','b')
 node(493,226,431,91,'跨进程调用 Describe','通过 gRPC 查询能力，不发送问题','y')
 ar(231,319,231,363,'b')
 ar(708,319,708,363,'y')
 node(26,368,412,82,'本地实现','没有实现就用默认逻辑','n')
 node(493,368,431,82,'远程实现','只对已声明的节点调用 Invoke','n')
 arrow([[231,452],[231,478],[377,478],[377,500]],'g')
 arrow([[708,452],[708,478],[570,478],[570,500]],'g')
 node(133,504,684,67,'本轮能力表　·　可用 Hook 与工具名','','g',7,22)
 strip(X,597,L,48,'远程发现失败、凭证错误或返回动作不合法时，本轮失败。','r',20.5)
})
module('2B','业务能在哪一步改变行为','HookContract  ·  AgentLoop','y',
 '阅读 Hook 的最短路线是先看左列时机，再看中间的方法名。只实现用得到的节点，其余阶段沿用默认逻辑。','hooks.proto HookContract AgentLoop',()=>{
 table(X,82,[156,341,401],[
  ['执行时机','可选 Hook','业务方可以做什么'],
  ['本轮开始','onRunStart','给出系统指令和本轮工具'],
  ['读取记忆','beforeRecall / afterRecall','提供事实，或过滤召回结果'],
  ['每次推理前','buildContext','整理本次调用的消息'],
  ['模型调用','beforeLLM / afterLLM','修改输入、使用自有模型或改写结果'],
  ['工具执行前','beforeTool','审核请求，修改后重新校验'],
  ['工具执行','executeTool / afterTool','执行业务工具，整理返回值'],
  ['回答定稿','finalizeAnswer','提交前调整最终文字'],
  ['记忆写入前','beforeMemoryWrite','提出、调整或丢弃记忆提案']
 ],48,20.3,'y')
 title(26,559,'每个节点只接受契约允许的动作','k',22)
 ;[['CONTINUE','沿用输入','b'],['MODIFY','替换数据','y'],['SKIP','提供替代结果等','n'],['TERMINATE','提前给出回答','g']].forEach(([a,b,c],i)=>node(26+i*228,576,214,72,a,b,c,4,19,18.8))
})
module('2C','模型为什么会被调用多次','AgentLoop.decideStep','b',
 'ReAct 可以理解为“先决定是否要查，再带着查到的结果继续回答”。每一步都重新检查取消信号，模型只提出行动，执行权在 Keel。','AgentLoop HostedAgentExecutionEngine RunContext',()=>{
 node(334,85,282,83,'1　组装本步输入','问题、记忆与已有结果','b')
 node(649,205,275,86,'2　请求模型','默认网关或自有模型','b')
 node(649,376,275,86,'3　解析模型返回','正文或工具请求','b')
 node(334,492,282,81,'4　判断下一步','回答已就绪吗？','y')
 node(26,376,275,86,'5　校验并执行工具','检查授权与参数','y')
 node(26,205,275,86,'6　回填工具结果','按原顺序加入消息','g')
 arrow('M619 125 Q775 121 785 200','b')
 ar(786,294,786,371)
 arrow('M786 465 Q774 539 620 533','b')
 tag(130,520,'需要工具','y',19)
 arrow('M331 533 Q171 538 163 467','y')
 ar(163,373,163,295,'g')
 arrow('M163 202 Q183 119 330 125','g')
 tag(119,147,'下一步','g',19)
 mid(475,254,'ReAct',31,720,'b')
 mid(475,294,'模型提出请求',22,640,'b');mid(475,327,'Keel 决定能否执行',22,640,'b')
 node(357,377,234,79,'回答定稿','进入提交事务','g',9,22,19)
 ar(475,489,475,460,'g');tag(537,481,'已有答案','g',18.7,112)
 strip(X,599,L,47,'工具返回后继续推理。本轮工具调用累计最多 64 次，超限则失败。','n',20)
})
module('2D','模型能看到多少上下文','ModelBudget  ·  ModelTokens','b',
 '模型只看到本次发送的消息与工具定义。Keel 会按完整轮次删去旧历史，并给输出预留空间。业务在 beforeLLM 直接返回结果时，默认网关的裁剪步骤会被跳过。','ModelBudget ModelTokens LlmGatewayClient',()=>{
 title(26,100,'默认模型的输入','k')
 const items=[['系统指令','onRunStart 提供，本轮有效','b'],['对话历史','选用同一会话内的完整成功轮次','v'],['长期事实与情景','由默认策略或召回 Hook 提供','g'],['当前问题','保留本轮提问','y'],['本轮工具交换','保留调用与结果的配对关系','b'],['可用工具定义','单独传入工具名称、说明和参数结构','r']]
 items.forEach(([t,b,c],i)=>{
  let v=124+i*44;rect(27,v,390,39,val(c,3),val(c),1.45,1)
  txt(43,v+27,t,21,570,ink)
  note(451,v+27,b,466,20.1,ink)
 })
 rule(427,124,427,383,'n',1.3)
 title(26,425,'预算示例','k',22);note(160,425,'上下文 32,768 Token，预留 8,192 给输出。',727,20.5)
 rect(26,447,674,53,P.b[3],P.b[1]);rect(700,447,224,53,P.y[3],P.y[1])
 mid(363,481,'可用于输入　24,576',21,620,'b')
 mid(812,481,'输出　8,192',21,620,'y')
 bullets(28,542,['默认按 256 KiB 裁剪消息与工具。Token 预算需单独启用。','超限时从最老的一整轮开始删。当前问题和工具定义仍装不下则失败。','启用 Token 预算后同时检查两种上限，并按模型选择分词器。'],891,20.6,43)
})
module('2E','工具从声明到执行','ToolSchema  ·  DockerSandbox','y',
 '工具名由业务方逐轮声明。即使模型给出一个看起来合理的调用，Keel 也要先核对授权、参数和调用 ID，再把请求交给实际执行者。','ToolSchema AgentLoop HostedAgentExecutionEngine DockerSandbox',()=>{
 title(X,99,'把工具交给模型之前','b')
 flow(X,121,L,75,[['本轮声明工具','onRunStart'],['核对实现与参数结构','ToolSchema'],['发给模型','可用工具定义','g']],45)
 ar(787,198,787,252,'y')
 tag(663,234,'模型请求调用','y')
 node(650,257,274,79,'检查请求','工具名、ID 与参数','y')
 node(335,257,257,79,'beforeTool','业务可改写请求','y')
 node(26,257,251,79,'再次校验','对改写结果生效','y')
 ar(647,296,596,296,'y');ar(332,296,281,296,'y')
 arrow([[153,338],[153,396],[165,396],[165,426]],'g')
 arrow([[153,396],[475,396],[475,426]],'g')
 arrow([[475,396],[783,396],[783,426]],'g')
 tag(334,381,'按工具名路由','g',19)
 node(26,431,278,125,'业务工具',['executeTool','查询库存或运费'],'b',8,21.5)
 node(336,431,278,125,'隔离脚本',['sandbox_shell','Docker 临时容器'],'n',8,21.5)
 node(646,431,278,125,'记忆提案',['propose_memory','仅产生待确认候选'],'g',8,21.5)
 note(26,602,'沙箱无网络，根文件系统只读。用完即释放，不可用时本次调用失败。',894,20.4,ink)
 note(26,637,'未授权、参数非法或调用 ID 重复时，整批工具都不会开始执行。',894,20.4,'r')
})
module('2F','哪些工具可以同时运行','ParallelTools  ·  afterTool','g',
 '示例中，仓库、商品、件数和目的地均已确定，查库存与算运费互不依赖。若计算运费必须先确定发货仓，就应当分步执行。','KeelHooks ParallelTools AgentLoop',()=>{
 note(X,98,'假设商品、上海仓、件数和杭州地址都已知。以下条带只示意先后关系。',896,20.9,ink)
 title(X,146,'默认串行','k',22)
 ar(200,159,915,159,'n','',1.6)
 ;[[174,'查库存',203,266,'b'],[229,'算运费',469,188,'y'],[284,'汇总',657,218,'g'],[401,'查库存',203,266,'b'],[456,'算运费',203,188,'y'],[511,'汇总',469,218,'g']].forEach(([y,t,x,w,c])=>{
   end(176,y+29,t,21,520,ink)
   rule(201,y+21,910,y+21,'#e1e5e6',1.25)
   rect(x,y,w,42,P[c][3],val(c),1.6,2)
   mid(x+w/2,y+28,t==='汇总'?'按调用顺序回填':t==='查库存'?'stock':'shipping',19,610,c)
 })
 title(X,371,'显式声明独立后并行','k',22)
 ar(272,377,914,377,'n','',1.6)
 rule(469,389,469,558,'g',1.55,'5 5')
 tag(666,435,'等待两个查询都完成','g',20)
 arrow([[781,327],[781,349],[668,349]],'g','6 6',1.8)
 tag(554,356,'并行可缩短等待','g',19)
 bullets(28,601,['只有连续且声明 parallelSafe 的独立业务工具可以并行。每实例默认 8 个工具线程。','普通工具与内置工具串行。并行组中任一调用失败时，Keel 尝试中断组内其他调用。'],893,20.2,37)
})
sheet(2,'推理循环与工具执行','模型提出“查库存、算运费”后，谁检查权限、执行查询，再把两个结果变成一句回答？',[
 ['发现业务实现','本地或远程'],['确定本轮能力','指令与工具'],['进入循环','ReAct'],['组织模型输入','控制上下文长度'],['校验工具请求','检查授权与参数'],['执行并回填','带结果回到 C']
],'例子　库存查询返回“有货”，运费查询返回“8 元”。下一步模型结合这两条结果生成回答，随后进入提交事务。')
// 第四页。用同一个用户的两个会话，解释历史、事实、提交和观测。
module('3A','换一个会话，还记得什么','SessionMemory  ·  AgentRegistry','b',
 '同一个用户可以开很多会话。历史跟着会话走，已确认的长期事实跟着用户与 Agent 走。这里假设收货城市已被确认。',
 'SessionMemory AgentRegistry MemoryData ShortTermStore LongTermStore',()=>{
 pen(26,80,625,410,'#fafdff','b',1.5,'9 5')
 mid(338,117,'同一范围　agt_shop  ×  u_17',23.5,670,'b')
 node(48,142,273,108,'会话 ses_08',['“上海仓有货吗？”','只读本会话历史'],'b',6,22,19)
 node(355,142,273,108,'新会话 ses_09',['“我的常用城市是？”','初次提问时历史为空'],'b',6,22,19)
 ar(185,253,185,325,'g','',2.5,true);ar(491,253,491,325,'g','',2.5,true)
 tag(338,296,'共享已确认的事实','g',20.5,260)
 drum(75,330,527,127,'长期记忆　FACT','常用收货城市  =  杭州','g',24)
 pen(675,80,249,410,'#fffdfc','r',1.5,'9 5')
 mid(799,117,'其他范围',23,650,'r')
 node(693,142,213,108,'用户 u_18',['即使使用相同','的 agt_shop'],'n',6,22,19)
 ar(799,254,799,328,'b')
 drum(694,330,211,126,'独立的记忆','无法读到 u_17','n',22)
 title(26,539,'查询时先核对身份与会话','k',22)
 bullets(27,586,['部门令牌限定可用的 Agent，userId、agentId、sessionId 要与会话一致。','DOCUMENT 可保存 JSON 文档，只有显式查询才会返回。'],896,20.5,38)
})
module('3B','历史、事实与情景怎样召回','DefaultMemoryPolicy','g',
 '默认策略先挑选合适的旧问答和事实。到每一次模型调用前，模型输入还要再经过 2D 的整体预算检查。两处限制的对象不同。',
 'DefaultMemoryPolicy MemoryData HistoryCache RunLimits application.properties',()=>{
 flow(26,80,898,76,[['beforeRecall','可用业务事实替代','y'],['读取同一份快照','检查事实和历史版本','g'],['afterRecall','业务可过滤结果','y']],48,'g',22,19)
 title(26,205,'①  同一会话中最近 6 个成功轮次','k',22.5)
 end(922,204,'示意　从较新的轮次开始选取',19,480,'n')
 ;['旧依赖失效','保留','超出预算','保留','保留','最新一轮'].forEach((t,i)=>{
   const c=i===0?'r':i===2?'y':'g'
   node(26+152*i,225,138,72,'第 '+(i+1)+' 轮',t,c,4,21,18.5)
 })
 note(27,335,'默认历史预算 160 KiB。保留完整问答对，按时间顺序交给模型。',896,20.8)
 table(26,358,[211,295,392],[
  ['其余来源','选择范围','进入模型的规则'],
  ['②  已确认事实','同一用户、同一 Agent','默认全部带入，上限 6,000 字节'],
  ['③  情景（可选）','其他会话的相似问答','余弦距离小于 0.35，最多 3 条']
 ],52,20.2,'g')
 note(26,556,'若 beforeRecall 提供替代事实，跳过 ② 和 ③。历史仍会检查依赖。',895,20.5)
 strip(26,587,898,54,'clearHistory 让旧轮次退出召回，仍保留原始消息、已确认事实和重放记录。','n',20)
})
module('3C','一句偏好怎样变成长期事实','propose_memory  ·  putFact','y',
 '用户只问运费，不会让杭州自动变成偏好。这里另外演示一次明确要求记住城市的提问，左侧是随问答生成提案，右侧是业务已经确认后的直接写入。',
 'DefaultMemoryPolicy AdminController KeelClient SessionMemory LongTermStore',()=>{
 title(27,104,'路径一　随问答提出候选','y',22.5);title(518,104,'路径二　业务已确认事实','b',22.5,408)
 node(26,126,452,74,'“请记住我的常用收货城市是杭州”','键和值都要逐字出现在问题中','w',6,21.8,19)
 ar(252,202,252,234,'y')
 node(26,238,452,79,'工具或写入前 Hook','propose_memory  /  beforeMemoryWrite','y',6,22,19)
 ar(252,319,252,357,'y');tag(330,344,'成功提交后','y',18.8,119)
 node(26,361,452,78,'待确认提案','管理员核对并确认后才生效','y')
 node(518,126,406,74,'业务后端读取事实与版本','先核对当前偏好','b',6,22,19)
 ar(721,202,721,234,'b')
 node(518,238,406,79,'SDK 调用 putFact','带上期望版本 revision','b')
 ar(721,319,721,357,'b')
 node(518,361,406,78,'要求会话空闲、版本一致','版本冲突时重新读取再决定','b')
 arrow([[252,441],[252,465],[396,465],[396,487]],'g');arrow([[721,441],[721,465],[560,465],[560,487]],'g')
 node(163,491,628,67,'FACT　常用收货城市  =  杭州','同一用户在其他会话也可召回','g',7,22,19)
 note(27,602,'默认不自动生成提案。业务可以开放记忆工具，也可以在写入前的 Hook 中提出候选。',896,20.1)
 note(27,638,'改写或删除事实会让依赖旧版本的派生数据失效，读取历史和索引时会再检查。',896,20.1)
})
module('3D','什么时候算真正答完','AgentStreamService.complete','g',
 '模型生成文字后还有一次提交。只有同一事务成功写入，Keel 才向订阅方发送完整回答和成功标志。取消先一步完成时，这次提交会整体回滚。',
 'AgentStreamService ShortTermStore runtime.sql memory.sql',()=>{
 flow(26,81,898,75,[['定稿','finalizeAnswer','b'],['处理记忆候选','beforeMemoryWrite','y'],['开始提交','数据库事务','g']],44,'b',22,19.6)
 ar(789,159,789,193,'g')
 pen(26,197,898,244,'#fbfefc','g',1.9,'8 5')
 title(45,233,'同一个 PostgreSQL 事务','g',23.5)
 ;[['t_keel_context_turn','追加可召回轮次和可选提案'],['t_keel_message','填入完整的助手回答'],['t_keel_session','更新会话时间'],['t_keel_run','仅当仍为 RUNNING 才改为 SUCCESS']].forEach(([a,b],i)=>{
   let y=277+i*45;rule(45,y-29,905,y-29,'#a9bbb3',1.1)
   mark(63,y-6,i+1,'g',12.5);txt(92,y,a,21.2,600,'k');txt(412,y,b,21,460,ink,'start',485)
 })
 ar(239,444,239,490,'g');ar(708,444,708,490,'r')
 tag(312,475,'写入成功','g',19);tag(796,475,'取消先完成','r',19)
 node(26,494,428,81,'提交后通知客户端','message 完整正文 → finish 确认','g',6,23,20)
 node(491,494,433,81,'回滚本次提交','保留已生效的取消状态','r',6,23,20)
 strip(26,600,898,47,'失败或取消都不会产生可召回的问答轮次。已经发生的外部操作由业务处理。','n',20)
})
module('3E','记忆存在哪里，如何翻页','HistoryCache  ·  VectorIndex  ·  PageSlice','b',
 '只接 PostgreSQL 就能使用会话、事实和精确查询。Redis 用于复用历史，pgvector 用于相似度查询。底部的限制用于 SDK 分页读取，与模型输入预算相互独立。',
 'MemoryData PageSlice HistoryCache VectorIndex keel.proto episodes.sql',()=>{
 drum(26,77,246,112,'Redis','可选 · 缓存历史','n',23)
 drum(321,77,307,112,'PostgreSQL','会话、运行、记忆原文','g',23.4)
 drum(677,77,247,112,'pgvector','可选扩展 · 向量索引','n',23)
 ar(275,133,317,133,'n','6 5',2.4,true);ar(632,133,673,133,'n','6 5')
 ;[['10 分钟过期','失效时回源主库'],['按键或全文直接查库','权威记录由事务写入'],['提交后异步生成','条目、情景分别启用']].forEach((items,i)=>{
   items.forEach((t,j)=>mid([149,475,801][i],225+31*j,t,19.9,480,ink,277))
 })
 rule(25,282,924,282)
 title(26,321,'SDK 分页读取','b',22.5)
 end(922,320,'单页响应最多 4 MiB，历史部分最多 3 MiB',20.3,500,'k')
 table(26,343,[192,349,357],[
  ['读取对象','继续读取用的返回字段','下一页取什么'],
  ['本会话历史','nextBefore','更早的完整问答'],
  ['长期条目','nextItemBefore','下一批事实或文档'],
  ['语义检索','nextSemanticOffset','更多相似的条目'],
  ['情景检索','nextEpisodeOffset','更多相似的问答']
 ],49,20.6,'b')
 note(26,634,'向量检索不可用时，仍可查询原始数据。读取时会核对范围、版本和向量模型。',896,20.5)
})
module('3F','慢在哪里，失败到哪一步','Telemetry  ·  Tasks.tsx  ·  Events.tsx','b',
 '先用受理时拿到的 runId 查任务状态。开始执行后，还可以沿 traceId 看等待、记忆、模型、工具和提交事件。异步事件可能缺失，任务终态以数据库为准。',
 'Telemetry AgentStreamService Tasks.tsx Events.tsx',()=>{
 title(26,105,'一次有预览的成功运行','k',22.5)
 end(923,104,'顺序示意，时长不按比例',19.5)
 const ts=[61,247,435,620,874]
 ar(40,176,916,176,'n','',1.75)
 ;['入队','线程接手','工具返回','首次预览','正式完成'].forEach((s,i)=>{
  let x=ts[i];circle(x,176,7.4,val(i>2?'g':'b'),'white',1.4);mid(x,154,s,19.8,580,ink,132)
 })
 ;[[1,208,'排队耗时','b'],[3,252,'首字延迟，含排队','g']].forEach(([i,y,t,c])=>{
   ar(61,y,ts[i],y,c,'',2,true);rule(ts[i],186,ts[i],y+3,c,1.2,'4 5')
   txt(ts[i]+16,y+6,t,19.5,570,c)
 })
 rule(61,186,61,255,'b',1.2,'4 5')
 table(26,279,[316,582],[
  ['OpenTelemetry 指标','怎样理解'],
  ['keel_queue_wait','入队到线程接手的时间，单位为毫秒'],
  ['keel_queue_depth','当前实例排队等待的任务数'],
  ['keel_first_output','无预览时，计算到完整回答可用，单位为毫秒'],
  ['keel_memory_hit_ratio','实例启动以来，默认召回选中任一类记忆的比例']
 ],43,20,'b')
 flow(26,518,898,72,[['任务监控','前台每 3 秒刷新','b'],['筛选执行失败','核对任务 ID','r'],['打开运行事件','查看阶段与耗时','g']],38,'b',21.6,18.9)
 note(26,634,'事件异步写入，可能缺失。查结果以任务终态为准，长时间未结束可手动取消。',895,20.3)
})
sheet(3,'记忆、提交与运行观测','为什么新会话还能记得用户偏好？一次回答怎样写入数据库，遇到故障又该从哪里查起？',[
 ['确定读取范围','用户、Agent、会话'],['召回旧信息','历史、事实、情景'],['处理候选','可选的记忆提案'],['提交本轮','事务决定结果'],['存储与查询','原文、缓存、索引'],['排查运行','任务与执行事件']
],'读图提示　只有已确认事实才会作为长期事实带入新会话。原始消息、可召回历史和长期记忆有各自的可见范围。')
// 总览。左侧保留从入口到返回的连线，右侧用一个业务问题对照代码结构。
const mainName='Keel 智能体运行架构'
const mainQ='“上海仓有货吗？一件寄到杭州运费多少？”　从接收问题到确认回答，Keel 做了哪些事？'
const primary=draw(()=>{
 header(0,mainName,mainQ)
 const left=(y,key,a,b)=>sec(35,y,key,a,b,'k',1398)
 const side=(y,key,a)=>sec(1467,y,key,a,'','k',497)
 function jump(n,fn){raw('<g data-page="'+n+'">');fn();raw('</g>')}
 jump(1,()=>{
 left(180,'A','用户提问与接入','模块 1　A–B')
 flow(35,242,823,85,[['业务后端','登录校验与业务授权','n'],['Java SDK','KeelClient.query','b'],['gRPC 服务','QueryServer','b']],42,'b',23.5,20)
 flow(901,242,532,85,[['管理控制台试调','HTTP + SSE','n'],['HTTP 接口','AgentController','b']],46,'b',23,20)
 arrow([[737,330],[737,355],[736,355],[736,382]],'b')
 arrow([[1311,330],[1311,365],[929,365],[929,382]],'b')
 node(511,386,475,74,'统一受理入口','AgentStreamService','b',5,23,20)
 note(37,397,'接入前，部门注册 Agent 并创建会话。',451,20.5)
 note(37,433,'业务后端传入用户、Agent、会话和问题。',451,20.5)
 note(1041,398,'受理后即可按 runId 取消。',380,20.5)
 note(1041,434,'断开订阅不会自动取消运行。',387,20.5)
 left(475,'B','登记任务与排队','模块 1　C–F')
 arrow([[745,463],[745,526],[163,526],[163,555]],'b')
 flow(35,559,1398,86,[['校验身份','部门与 Agent 归属','b'],['锁定会话','核对 requestId','b'],['创建 Run','记录问题与占位','b'],['申请执行名额','进程内线程池','y'],['提交受理事务','accepted · 任务号','g']],41,'b',23,19.8)
 arrow([[1309,647],[1309,685],[1125,685],[1125,707]],'b')
 node(811,711,622,82,'工作线程接手，开始执行','meta 事件带回 runId 与 traceId','b',5,23,20.3)
 node(35,711,358,82,'已有终态的相同请求','直接重放，不重复执行','g',5,22.5,20)
 node(423,711,358,82,'会话忙或容量不足','拒绝新任务，返回错误','r',5,22.5,20)
 arrow([[403,648],[403,677],[215,677],[215,707]],'g')
 arrow([[450,648],[450,677],[602,677],[602,707]],'r')
 arrow([[1022,648],[1022,677],[706,677],[706,707]],'r')
 })
 jump(2,()=>{
 left(835,'C','运行时与推理循环','模块 2　A–F')
 arrow([[1122,796],[1122,891],[250,891],[250,914]],'b')
 flow(35,918,1398,82,[['发现 Hook','本地查找或远程握手','b'],['确定指令与工具','onRunStart','y'],['召回记忆','历史、事实与可选情景','g'],['准备首步输入','问题、记忆和可用工具','b']],53,'b',23.5,20.5)
 arrow([[1277,1003],[1277,1032],[731,1032],[731,1062]],'b')
 const sidePanel=(x,c,head,infos)=>{
  pen(x,1066,303,519,'#fff',c,1.6,'7 6')
  mid(x+152,1106,head,23.5,670,c,284)
  infos.forEach(([a,b,s,k],i)=>node(x+17,1130+i*151,269,116,a,[b,s],k,5,22,19.9))
 }
 sidePanel(35,'y','执行工具',[
  ['业务工具','业务实现 executeTool','例　查库存、算运费','y'],
  ['隔离脚本','sandbox_shell','临时 Docker 容器','n'],
  ['记忆提案','propose_memory','生成待确认候选','g']
 ])
 sidePanel(1130,'b','业务扩展与模型',[
  ['默认模型网关','Chat Completions','支持流式预览','b'],
  ['自有模型','beforeLLM 返回结果','跳过默认模型调用','n'],
  ['本地或远程 Hook','Spring / SPI 实现','或 gRPC 回调','y']
 ])
 node(577,1066,309,81,'1　组织本步上下文','检查输入预算','b',8,22.5,19)
 node(858,1172,229,86,'2　请求模型','发送消息与工具','b',7,22.5,19)
 node(858,1351,229,86,'3　解析模型返回','回答或工具请求','b',7,22.5,19)
 node(578,1495,306,90,'4　判断下一步','回答已就绪吗？','y',7,23,20)
 node(381,1351,230,86,'5　校验并执行','授权、参数、调用 ID','y',7,22.5,19)
 node(381,1172,230,86,'6　回填结果','按原调用顺序','g',7,22.5,19)
 arrow('M889 1106 Q972 1106 972 1168','b')
 ar(972,1261,972,1347,'b')
 arrow('M972 1440 Q972 1540 888 1540','b')
 arrow('M574 1540 Q496 1540 496 1441','y')
 ar(496,1348,496,1262,'g')
 arrow('M496 1168 Q496 1106 573 1106','g')
 ar(378,1394,342,1394,'y','',2,true);ar(1090,1214,1126,1214,'b','',2,true)
 tag(423,1508,'需要工具','y',19.8,120)
 tag(419,1118,'下一步','g',19.8,115)
 mid(732,1260,'ReAct',41,710,'b',224)
 underline(675,1274,115,'y',2.3)
 mid(734,1315,'AgentLoop',24,600,'k')
 mid(734,1366,'模型提出请求',22.6,540,'k',228)
 mid(734,1406,'Keel 控制执行',22.6,540,'k',228)
 })
 jump(3,()=>{
 left(1645,'D','回答提交与记忆存储','模块 3　A–E')
 arrow([[731,1588],[731,1700],[189,1700],[189,1721]],'g')
 tag(812,1630,'回答已就绪','g',20,155)
 flow(35,1725,1398,88,[['定稿','可调整最终回答','b'],['处理记忆提案','可提出、修改或丢弃','y'],['数据库事务','回答、轮次与终态','g'],['成功后通知','message → finish','g']],55,'g',23.2,20)
 ar(895,1816,895,1858,'g')
 tag(983,1846,'一起提交','g',19,116)
 pen(35,1862,1398,155,'#fbfefc','g',1.6,'7 5')
 node(55,1884,426,108,'会话历史','完整轮次 · 限当前会话','g',5,23,20)
 node(522,1884,425,108,'可选记忆提案',['随成功问答保存为候选','确认后才写入长期事实'],'g',5,23,19)
 node(989,1884,424,108,'运行记录','任务状态 · 正文 · 追踪标识','b',5,23,20)
 ar(734,2019,734,2072,'g')
 drum(35,2076,392,106,'Redis　可选','近期历史缓存','n',23.5)
 drum(492,2076,484,106,'PostgreSQL','保存会话、运行记录和长期记忆','g',25)
 drum(1041,2076,392,106,'pgvector　可选扩展','情景和条目的相似度检索','n',23.5)
 ar(488,2132,432,2132,'n','6 5',2.1,true);ar(980,2132,1037,2132,'n','6 5',2.1)
 })
 jump(1,()=>{
 left(2220,'E','客户端看到的结果','模块 1　F　 /　 模块 3　D')
 node(35,2287,358,117,'可选的 preview',['执行中展示草稿','发生错误或取消时清除'],'y',6,23,20)
 ar(397,2346,444,2346,'g')
 node(448,2287,595,117,'“上海仓有货，一件寄到杭州运费 8 元。”','message 用完整正文替换草稿','g',6,24,20)
 ar(1046,2346,1094,2346,'g')
 node(1098,2287,335,117,'finish　成功确认','此时可以显示已完成','g',6,23.5,20)
 })
 side(180,'F','先看清三方分工')
 pen(1467,242,498,409,'#fdfdfc','k',1.55)
 ;[['业务系统','识别用户、判断业务权限，','提供库存与运费查询接口。','b'],['模型','理解问题，提出所需工具和参数，','根据返回的数据组织回答。','y'],['Keel','登记任务，组织上下文，校验并','执行工具，保存结果和运行记录。','g']].forEach(([k,a,b,c],i)=>{
   let y=282+i*131
   title(1491,y,k,c,24);lines(1491,y+35,[a,b],21.5,33,ink,460,451)
   if(i<2)rule(1490,y+91,1940,y+91,'#a0a9aa',1.1)
 })
 side(688,'G','跟着一次提问走')
 pen(1467,752,498,818,'#fff','b',1.75)
 note(1491,790,'示例假设商品、发货仓和目的地都已知。',445,20.4)
 const steps=[
  ['1B','业务后端提交问题','在购物助手的会话 ses_08 中提问。'],
  ['1D','Keel 受理任务','返回任务号，等待工作线程接手。'],
  ['2B','业务开放两个工具','由 onRunStart 声明本轮可用工具。'],
  ['3B','读取可用记忆','把选出的历史和事实交给模型。'],
  ['2C','第一次调用模型','模型请求 stock 和 shipping。'],
  ['2F','执行两次查询','上海仓有货，寄到杭州需 8 元。'],
  ['2C','第二次调用模型','带着两条结果，模型生成回答。'],
  ['3D','保存回答，通知前端','提交成功后返回完整正文。']
 ]
 steps.forEach(([id,a,b],i)=>{
  const y=842+i*93,c='nbyg'[id[0]]
  raw('<g data-detail="'+id+'">')
  if(i<7)ar(1512,y+22,1512,y+68,c,'',1.65)
  mark(1512,y,i+1,c,17)
  txt(1551,y+7,a,22,640,'k','start',318);end(1937,y+7,id,18.5,620,c)
  txt(1551,y+39,b,19.8,450,'#35454a','start',394)
  raw('</g>')
 })
 side(1604,'H','从图里找到代码')
 table(1467,1666,[185,313],[
  ['项目目录','先从这里读起'],
  ['keel-api','消息、工具定义和 Hook 协议'],
  ['keel-client','Java SDK、gRPC 协议'],
  ['keel-server','接入、调度、存储、网关'],
  ['keel-runtime','AgentLoop 与 Hook 契约'],
  ['frontend','控制台、试调与任务监控']
 ],55,20.7,'n')
 jump(3,()=>{
 side(2033,'I','排查运行问题')
 pen(1467,2097,498,307,'#fff','n',1.6)
 node(1487,2118,458,74,'任务监控','按 Agent、状态筛选，支持取消','b',5,22.5,19.5)
 ar(1716,2195,1716,2227,'b')
 node(1487,2231,458,74,'运行事件与 OpenTelemetry','用任务号查事件，用 traceId 串联步骤','g',5,22,19)
 note(1489,2347,'排队多久？首字多慢？有没有命中记忆？',458,20.1)
 note(1489,2381,'查看模块 3F 的时间轴与指标。',458,20.1)
 })
 footer('读图顺序　先沿左侧 A–E 看完整路径，再按右侧 G 的编号查分图。库存、运费和金额均为示例，实际查询由业务方提供。')
})
pages[0]={no:0,name:mainName,q:mainQ,ids:[],body:primary}
// 组装图复用所有分图。每块的尺寸与三张分组图相同。
const BW=6000,BH=3290
const groups=[
 {id:1,tone:'b',line:'接收请求，管理任务',guide:'同一会话同时只执行一轮，任务号从受理起就能使用。'},
 {id:2,tone:'y',line:'组织推理，执行工具',guide:'先确定可用能力，模型提出请求，Keel 校验并执行。'},
 {id:3,tone:'g',line:'读取记忆，确认结果',guide:'推理前召回，回答后提交，运行事件贯穿全过程。'}
]
const trail=[
 ['1B','提交问题','在购物助手的已有会话里提问','业务后端从登录信息取得用户身份，在已有会话里问“上海仓有货吗？一件寄到杭州运费多少？”假设系统知道具体商品。'],
 ['1D','登记任务','先收到任务号，随后开始执行','当 Keel 返回 accepted，客户端已经可以取消任务。工作线程开始执行后，meta 还会给出一条用来查运行轨迹的 traceId。'],
 ['2B','开放工具','声明库存和运费两项查询','业务方事先实现了两个查询接口。这一轮，它通过 onRunStart 让模型看到 stock 和 shipping 的名称、说明与参数要求。'],
 ['3B','召回记忆','选取当前用户可用的历史和事实','旧问答可以补充正在讨论的商品。Keel 只读取有权限、未失效且符合长度限制的内容。新会话也可以从空历史开始。'],
 ['2C','第一次推理','模型提出两个工具请求','当前没有实时库存和运费。模型先提出两条工具请求，包含工具名、调用 ID 和参数，Keel 再核对本轮的授权与参数。'],
 ['2F','查询业务系统','上海仓有货，寄到杭州需要 8 元','这里两条查询互不依赖。只有业务显式声明允许并行，Keel 才可能同时发起查询。假设查询结果分别为“有货”和“8 元”。'],
 ['2C','第二次推理','模型结合工具返回值生成回答','Keel 按调用顺序把两条结果补回上下文。模型这次给出了“上海仓有货，一件寄到杭州运费 8 元。”这条文字还要经过提交。'],
 ['3D','提交并确认','完整回答替换草稿，显示已完成','Keel 一起写入回答、轮次和成功状态。提交之后，message 发送完整正文，finish 确认成功。下次询问时，这一轮才有资格作为历史被选中。']
]
const board=draw(()=>{
 txt(49,117,'Keel 架构全图',78,720,'k')
 underline(48,144,497,'k',4.2);underline(77,156,226,'y',3.7)
 txt(54,222,'18 个小模块　→　3 组能力　→　1 套共享运行基座',39,520,'k')
 txt(55,279,'从下往上看组成，从左往右读底部的问答示例。',31,470,muted)
 end(5949,92,'Keel     /     '+VERSION,34,620,'b')
 end(5949,162,'每一列都能独立阅读，模块编号对应三张分组图。',35,540,ink)
 const legend=[['b','主流程'],['g','读取或提交'],['y','分支或循环'],['r','失效或取消'],['n','可选或异步','12 9']]
 legend.forEach(([c,t,d],i)=>{
  const x=4388+318*i
  ar(x,241,x+80,241,c,d,3.5);txt(x+99,253,t,30,540,c)
 })
 box(2100,45,1800,212,'k',8,'',2.9)
 mid(3000,132,'Keel　智能体运行基座',63,720,ink)
 mid(3000,207,'把业务提出的问题，变成一条可追溯、已提交的回答。',35.5,500,'k')
 ;[0,1,2].forEach(i=>{
  const u=1000+i*2000,c=groups[i].tone
  if(i===1)ar(u,380,u,263,c,'',4.5)
  else {const target=i?3610:2390;arrow([[u,380],[u,321],[target,321],[target,263]],c,'',4.5)}
 })
 groups.forEach(({id,tone,line,guide},i)=>{
  const ox=i*2000
  save(ox,0,()=>{
   pen(13,386,1974,2380,'#fff',tone,2.7)
   raw('<g data-page="'+id+'">')
   box(35,404,1930,146,tone,5,'',1.9)
   mark(117,478,id,tone,44)
   txt(200,466,pages[id].name,45,710,ink)
   txt(204,516,line,30,590,tone)
   end(1926,494,guide,29,500,ink,1010)
   raw('</g>')
   pages[id].ids.forEach((key,j)=>save(35+j%2*980,593+Math.floor(j/2)*725,()=>raw(panels[key].inner),1,'data-panel="'+key+'"'))
  },1,'data-cluster="'+id+'"')
 })
 txt(46,2857,'用一轮问答串起三组能力',42,670,'k')
 underline(46,2872,464,'k',2.85)
 txt(643,2858,'“上海仓有货吗？一件寄到杭州运费多少？”',37.5,500,ink)
 end(5953,2856,'示例值由假设的业务查询提供。',28,470,muted)
 trail.forEach(([id,a,b],i)=>{
  const x=40+i*749,c=groups[+id[0]-1].tone
  raw('<g data-detail="'+id+'" data-step="'+i+'">')
  box(x,2937,674,211,c,6,'',2.35)
  mark(x+73,3013,i+1,c,29)
  txt(x+134,3027,a,39,680,ink,'start',419)
  end(x+628,3025,id,32,620,c)
  mid(x+337,3100,b,31,490,'k',624)
  raw('</g>')
  if(i!==7)ar(x+680,3042,x+742,3042,'b','',3.1)
 })
 rule(39,3207,5961,3207,'#abb7b9',1.9)
 txt(42,3260,'模块 1 负责接入和交付，模块 2 负责推理和工具，模块 3 提供贯穿问答的记忆、事务和观测能力。',28.4,510,muted)
 end(5958,3260,'Keel    /    架构图谱',28.4,600,muted)
})
function single(panel){
 return draw(()=>{
   save(25,16,()=>raw(panel.inner))
   rule(26,700,974,700,'#aeb7b9',1.15)
   txt(27,733,'Keel    /    模块 '+panel.id+'　'+pages[+panel.id[0]].name,18.5,550,'#3d525f')
   end(971,733,VERSION,18.5,500,'#576367')
 })
}
export {here,out,VERSION,W,H,BW,BH,pages,groups,panels,trail,board,single,svg,esc,chromium,put}
