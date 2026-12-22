/* DocuMind 图集的布局、文案和源码入口。浏览器直接使用，Node 负责校验和导出 draw.io。 */
'use strict';
const Atlas = (() => {
  const width = 1440, height = 960;
  const pages = [];
  const colors = {
    ink:   ['#142F46', '#F0F4F7', '#ACBDCA'],
    quick: ['#184FA8', '#EDF4FF', '#91AFE2'],
    agent: ['#006D62', '#E5F6F1', '#79BEB2'],
    gate:  ['#984810', '#FFF3E3', '#E4AB64'],
    warn:  ['#A13638', '#FFF0EE', '#E29B96'],
    pale:  ['#526878', '#F6F8FA', '#D0DAE0'],
  };
  const modes = {both: '共用架构', ingest: '文档入库', quick: '快速回答', agent: '智能推理', ops: '运行与维护', eval: '效果评测'};
  const ink = '#142F46', sub = '#435D6F', white = '#FFFFFF', rule = '#D3DFE5';
  const tone = key => colors[key]?.[0] || key;
  const refs = {
    AgentAttachments: 'backend/documind-L3-agent/src/main/java/com/documind/agent/AgentAttachments.java',
    AgentEvidence: 'backend/documind-L3-agent/src/main/java/com/documind/agent/AgentEvidence.java',
    AgentGuide: 'docs/agent.md',
    AgentHooks: 'backend/documind-L3-agent/src/main/java/com/documind/agent/AgentHooks.java',
    AgentSources: 'backend/documind-L3-agent/src/main/java/com/documind/agent/AgentSources.java',
    AgentStore: 'backend/documind-L3-agent/src/main/java/com/documind/agent/AgentStore.java',
    AgentTask: 'backend/documind-L3-agent/src/main/java/com/documind/agent/AgentTask.java',
    App: 'frontend/src/app/App.tsx',
    AsyncConversationSummaryDispatcher: 'backend/documind-L3-rag/src/main/java/com/documind/rag/service/AsyncConversationSummaryDispatcher.java',
    BizChangeLogRecordService: 'backend/documind-L1-repository/src/main/java/com/documind/repository/audit/service/impl/BizChangeLogRecordService.java',
    ChatAttachmentService: 'backend/documind-L3-rag/src/main/java/com/documind/rag/attachment/ChatAttachmentService.java',
    ChatTaskCluster: 'backend/documind-L3-rag/src/main/java/com/documind/rag/service/ChatTaskCluster.java',
    ChatTaskService: 'backend/documind-L3-rag/src/main/java/com/documind/rag/service/ChatTaskService.java',
    CitationMarkers: 'backend/documind-L3-rag/src/main/java/com/documind/rag/service/CitationMarkers.java',
    Compose: 'deploy/compose.yaml',
    Config: 'deploy/application.yml',
    DelegatingTransactionListener: 'backend/documind-L0-foundation/src/main/java/com/documind/foundation/mq/producer/DelegatingTransactionListener.java',
    DocumentChunkingService: 'backend/documind-L1-doc/src/main/java/com/documind/doc/chunk/blockaware/DocumentChunkingService.java',
    DocumentExtractor: 'backend/documind-L1-doc/src/main/java/com/documind/doc/parser/DocumentExtractor.java',
    DocumentSupersession: 'backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/DocumentSupersession.java',
    DynamicEmbeddingBatcher: 'backend/documind-L1-repository/src/main/java/com/documind/repository/embedding/impl/DynamicEmbeddingBatcher.java',
    EvalGuide: 'evaluation/README.md',
    EvidenceBuilder: 'backend/documind-L3-rag/src/main/java/com/documind/rag/prompt/EvidenceBuilder.java',
    EvidenceGap: 'backend/documind-L3-rag/src/main/java/com/documind/rag/service/EvidenceGap.java',
    EvidenceSnapshot: 'backend/documind-L3-rag/src/main/java/com/documind/rag/prompt/EvidenceSnapshot.java',
    Feedback: 'docs/feedback.md',
    GroundingService: 'backend/documind-L3-rag/src/main/java/com/documind/rag/service/GroundingService.java',
    ImageEnrichmentService: 'backend/documind-L2-kb/src/main/java/com/documind/kb/multimodal/ImageEnrichmentService.java',
    IngestGuide: 'docs/ingestion.md',
    JevDecisionClient: 'backend/documind-L1-repository/src/main/java/com/documind/repository/rerank/JevDecisionClient.java',
    JevDecisionPolicy: 'backend/documind-L3-agent/src/main/java/com/documind/agent/JevDecisionPolicy.java',
    JevQuickAnswerService: 'backend/documind-L3-rag/src/main/java/com/documind/rag/service/JevQuickAnswerService.java',
    JevRouter: 'backend/documind-L3-agent/src/main/java/com/documind/agent/JevRouter.java',
    Judge: 'evaluation/judge_dm200.py',
    KeelAgentChat: 'backend/documind-L3-agent/src/main/java/com/documind/agent/KeelAgentChat.java',
    KeelAgentConfiguration: 'backend/documind-L3-agent/src/main/java/com/documind/agent/KeelAgentConfiguration.java',
    KnowledgeBaseCleanupConsumer: 'backend/documind-L2-kb/src/main/java/com/documind/kb/mq/KnowledgeBaseCleanupConsumer.java',
    KnowledgeChunkMapper: 'backend/documind-L2-kb/src/main/java/com/documind/kb/dao/mapper/KnowledgeChunkMapper.java',
    KnowledgeDataSourceService: 'backend/documind-L2-kb/src/main/java/com/documind/kb/datasource/KnowledgeDataSourceService.java',
    KnowledgeDataSourceWorker: 'backend/documind-L2-kb/src/main/java/com/documind/kb/datasource/KnowledgeDataSourceWorker.java',
    KnowledgeDocumentChunkConsumer: 'backend/documind-L2-kb/src/main/java/com/documind/kb/mq/KnowledgeDocumentChunkConsumer.java',
    KnowledgeDocumentChunkTransactionChecker: 'backend/documind-L2-kb/src/main/java/com/documind/kb/mq/KnowledgeDocumentChunkTransactionChecker.java',
    KnowledgeDocumentController: 'backend/documind-L2-kb/src/main/java/com/documind/kb/controller/KnowledgeDocumentController.java',
    KnowledgeDocumentIndexWriter: 'backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeDocumentIndexWriter.java',
    KnowledgeDocumentTaskService: 'backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/KnowledgeDocumentTaskService.java',
    Manage: 'deploy/manage.py',
    Measure: 'evaluation/measure_dm200.py',
    MinimalAgent: 'backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/MinimalAgent.java',
    ParallelRecall: 'backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/ParallelRecall.java',
    PgKnowledgeVectorSearchService: 'backend/documind-L2-kb/src/main/java/com/documind/kb/service/impl/PgKnowledgeVectorSearchService.java',
    PipelinePy: 'backend/docreader/pipeline.py',
    Policy: 'docs/evidence-policy.md',
    Pom: 'backend/pom.xml',
    RagChatController: 'backend/documind-L3-rag/src/main/java/com/documind/rag/controller/RagChatController.java',
    RagChatProperties: 'backend/documind-L3-rag/src/main/java/com/documind/rag/config/RagChatProperties.java',
    RagChatRequest: 'backend/documind-L3-rag/src/main/java/com/documind/rag/controller/dto/RagChatRequest.java',
    RagChatService: 'backend/documind-L3-rag/src/main/java/com/documind/rag/service/RagChatService.java',
    RagHistoryStore: 'backend/documind-L3-rag/src/main/java/com/documind/rag/history/RagHistoryStore.java',
    RagPromptBuilder: 'backend/documind-L3-rag/src/main/java/com/documind/rag/prompt/RagPromptBuilder.java',
    RagRetrievalService: 'backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RagRetrievalService.java',
    RagTraceRecorder: 'backend/documind-L3-rag/src/main/java/com/documind/rag/trace/RagTraceRecorder.java',
    ReaderGuide: 'backend/docreader/README.md',
    Replay: 'evaluation/replay_search_feedback.py',
    Report: 'evaluation/report_dm200.py',
    ResourceLimiter: 'backend/documind-L1-repository/src/main/java/com/documind/repository/rerank/ResourceLimiter.java',
    RetrievalFeedbackController: 'backend/documind-L3-rag/src/main/java/com/documind/rag/controller/RetrievalFeedbackController.java',
    RetrievalGuide: 'docs/retrieval.md',
    RetrievalMemoryService: 'backend/documind-L3-rag/src/main/java/com/documind/rag/service/RetrievalMemoryService.java',
    RetrievalPipeline: 'backend/documind-L3-rag/src/main/java/com/documind/rag/retrieval/RetrievalPipeline.java',
    ReviewAnchor: 'backend/documind-L3-agent/src/main/java/com/documind/agent/ReviewAnchor.java',
    Run: 'evaluation/run_dm200.py',
    RuntimeSettings: 'backend/documind-L4-app/src/main/java/com/documind/app/system/RuntimeSettings.java',
    SaTokenConfig: 'backend/documind-L1-identity/src/main/java/com/documind/identity/config/SaTokenConfig.java',
    ScheduleRefreshProcessor: 'backend/documind-L2-kb/src/main/java/com/documind/kb/schedule/ScheduleRefreshProcessor.java',
    SettingsController: 'backend/documind-L4-app/src/main/java/com/documind/app/system/SettingsController.java',
    Stream: 'frontend/src/api/stream.ts',
    Supervisor: 'deploy/supervisor.py',
    Verify: 'deploy/verify-chat-cluster.py',
  };

  // 浏览页的读图提示。页码与 #p01 等本地链接保持稳定。
  const tips = [
    "从 mode 分流处开始读。蓝线在 DocuMind 内完成规划，绿线经 Keel 调度工具。两边最终都回到同一套任务协议。",
    "先查本机基础服务，再分开检查 9095 的问答连接和 9096 的回调。端口号采用同机示例。",
    "对照 published_parse_version 和当前任务版本，找出检索开始读到新文档的时点。",
    "按文件类型追踪解析引擎。预览时，分别检查 content、contextHeader 和 contextBody，确认表格或代码仍能定位原文。",
    "区分数据源同步、单文档刷新与版本交接。排查有效期问题时，结合本次提问时刻判断。",
    "先沿实线追踪正常提交。若半消息状态不明，再沿回查分支验证任务、文档和版本能否一一对应。",
    "从证据快照向下读。核对这次返回的是带引用的原文直答、经过核验的生成答案，还是标明来源的检索摘录。",
    "沿语义和关键词两条支路走到融合点。特别留意智能推理在什么地方绕过候选级 JEV。",
    "先找能提前结束的位置，再看允许调用工具的条件。资源压力取数据库、向量、JEV 和生成池的最高值。",
    "锁定一个来源编号，对比检索命中、快照中可见的文字和最后发给模型的上下文。",
    "同一个 conversationId 可以切换模式。追问时检查模型实际能读到哪段历史，以及附件是否属于这条用户消息。",
    "分开追踪执行任务的节点和接收订阅的节点。接管时前端按 snapshot 替换全文和序号，避免重复追加。",
    "本机 JEV 使用 WorkBuddyAI 的 DeepSeek，reasoning_effort 为 none。智能推理封盘时，Keel 生成使用 medium。",
    "先核对管理员和草稿的 revision，再确认 Java 进程是否重启成功。只有实际生效的覆盖项会改变服务行为。",
    "开启检索诊断后才能查阅对应的 sent 明细。定位问题请先看原始任务，重新回放会使用当前配置。",
    "比较前五名与全部证据，再看有据正确率。两轮共用固定题集，但运行条件不同，无答案题的分母只有 20。",
    "从左至右读参与方，从上至下读时序。蓝色工具阶段可重复，最后一次回调决定交回的正文和引用。",
    "区分持久化的会话绑定和带截止时间的 Redis 任务。首次运行绑定 runId，随后的回调必须匹配。",
    "先按任务选工具。发现文档用 list_documents，已知来源用 read，需要核对不同条件时再考虑 search_batch。",
    "这个手册例子用于演示多跳。先找出新旧版本，再并行查两个条款，逐项引用后计算差值。",
    "首判建议再查时，先核对缺口能否定位。没有有效定位不能随意生成工具调用。GAP_LOOKUP 本身不请求 JEV。",
    "误读纠偏的一条明确规则是 misread ≥ 0.85、kb_has_answer ≥ 0.80 且 missing_evidence < 0.72。定位引文须能在可见证据中核实。",
    "两条路径先区分空快照和背景材料，再检查检索是否成功。仅命中实体名称无法证明所问的具体属性。",
    "阶段一只按本轮证据回答。通用回答发生在 DocuMind 服务端，使用独立请求，发送与发布之前各检查一次策略。",
  ];

  // 坐标以图纸左上角为原点。分组与边在两种格式中使用同一套几何信息。
  function page(number, mode, title, lead, summary, question, answer, links, draw) {
    const num = String(number).padStart(2, '0');
    const pic = {id:'p' + num, title:num + ' ' + title, width, height, section:modes[mode],
      mode, tip:tips[number-1], focus:lead, summary, q:question, a:answer, code:[], parts:[], groups:[]};
    for (const [key,note] of Object.entries(links)) {
      if (!refs[key]) throw Error('未登记源码 ' + key);
      const path = refs[key];
      pic.code.push({name:path.split('/').pop(), path, note});
    }
    const add = part => pic.parts.push(part);
    let parent;
    function text(x, y, value, size=22, color='ink', bold=false, align='left', max=0) {
      const w = max || (align === 'left' ? width-x-30 : align === 'right' ? x-30 : Math.min(x,width-x)*2-30);
      const left = align === 'center' ? x-w/2 : align === 'right' ? x-w : x;
      add({type:'text',x:left,y:y-size*.68,w,h:size*1.36,value,size,fill:tone(color),align,bold,parent});
    }
    function rect(x,y,w,h,fill,stroke='none',r=0,sw=1.6) {
      add({type:'rect',x,y,w,h,fill,stroke,r,sw,parent});
    }
    function dot(x,y,r=6,fill=ink) {
      add({type:'ellipse',x:x-r,y:y-r,w:r*2,h:r*2,fill:tone(fill),stroke:'none',sw:0,parent});
    }
    function line(points, color='pale', arrow=false, dashed=false, sw=2.4, edge={}) {
      add({type:'line',points,stroke:tone(color),arrow,dashed,sw,...edge});
    }
    function group(x,y,w,h,content) {
      const id='g'+pic.groups.length;
      const box={id,x,y,w,h};
      pic.groups.push(box);
      parent=box;
      content();
      parent=null;
      return box;
    }
    // 普通节点按内容垂直居中。深色用于控制权交接，浅色用于读写和校验。
    function box(x,y,w,h,key,heading,lines=[],dark=false) {
      const [fg,bg,border]=colors[key];
      return group(x,y,w,h,()=>{
        rect(x,y,w,h,dark?fg:bg,dark?fg:border,13);
        const rows=Array.isArray(lines)?lines:[lines];
        const mid=x+w/2, first=y+h/2-(rows.length?rows.length*15+4:0);
        text(mid,first,heading,25,dark?white:fg,true,'center',w-22);
        rows.forEach((s,i)=>text(mid,first+36+i*30,s,21,dark?white:ink,false,'center',w-20));
      });
    }
    const sides={l:[0,.5],r:[1,.5],t:[.5,0],b:[.5,1]};
    const anchor=(node,[ax,ay])=>[node.x+node.w*ax,node.y+node.h*ay];
    function link(a,b,color='pale',exit='r',entry='l',via=[],dashed=false) {
      const start=sides[exit]||exit, end=sides[entry]||entry;
      line([anchor(a,start),...via,anchor(b,end)],color,true,dashed,3,{from:a.id,to:b.id,start,end});
    }
    function row(boxes,color='pale') {
      boxes.slice(1).forEach((b,i)=>link(boxes[i],b,color));
    }
    function label(x,y,value,key='ink',w=0) {
      text(x,y,value,22,key,true,'left',w);
    }
    function note(x,y,w,key,heading,lines) {
      const rows=Array.isArray(lines)?lines:[lines];
      const h=38+rows.length*31;
      group(x,y,w,h,()=>{
        rect(x,y+1,5,h-6,tone(key),'none',2);
        text(x+20,y+13,heading,24,key,true,'left',w-22);
        rows.forEach((s,i)=>text(x+20,y+51+i*31,s,21,sub,false,'left',w-21));
      });
    }
    function table(x,y,widths,head,rows,rh=69) {
      const span=widths.reduce((a,b)=>a+b,0);
      rect(x,y,span,56,ink,'none',7);
      let pos=x;
      head.forEach((s,i)=>{text(pos+17,y+28,s,21,white,true,'left',widths[i]-26);pos+=widths[i]});
      rows.forEach(([key,...cells],r)=>{
        const top=y+56+r*rh;
        rect(x,top,span,rh,r%2?'#F5F8FA':white);
        rect(x,top+rh-1,span,1,rule);
        let left=x;
        cells.forEach((cell,c)=>{
          const rows=Array.isArray(cell)?cell:[cell];
          rows.forEach((s,i)=>text(left+17,top+rh/2+29*(i-(rows.length-1)/2),s,21,c?ink:key,!c,'left',widths[c]-27));
          left+=widths[c];
        });
      });
    }
    function sequence(columns,events,y=162,bottom=832) {
      const step=1328/columns.length, x=i=>56+step*(i+.5);
      const dy=(bottom-y-64)/events.length;
      columns.forEach(([name,key],i)=>{
        rect(x(i)-step/2+5,y,step-10,57,tone(key),'none',8);
        text(x(i),y+28,name,23,white,true,'center',step-22);
        // 跨列的消息标签占用中间生命线的空间，直接分段以便在 draw.io 里编辑。
        let top=y+57;
        events.forEach(([a,b],j)=>{
          if(i<=Math.min(a,b) || i>=Math.max(a,b))return;
          const axis=y+57+dy*(j+.75);
          if(axis-40>top)line([[x(i),top],[x(i),axis-40]],colors[key][2],false,true,2);
          top=axis-4;
        });
        line([[x(i),top],[x(i),bottom]],colors[key][2],false,true,2);
      });
      events.forEach(([a,b,caption,key='ink',ret=false],i)=>{
        const cy=y+57+dy*(i+.75);
        line([[x(a),cy],[x(b),cy]],key,true,ret,2.6);
        dot(x(a),cy,4.8,key);
        const mid=(x(a)+x(b))/2, space=Math.abs(x(a)-x(b))-18;
        text(mid,cy-21,caption,21,key,true,'center',space);
      });
    }

    const theme=mode==='quick'?'quick':mode==='agent'?'agent':'ink';
    rect(56,43,7,77,tone(theme),'none',3);
    text(85,64,title,38,'ink',true,'left',1040);
    text(85,111,lead,22,sub,false,'left',1290);
    text(1384,64,pic.section+'    /    '+num,23,theme,true,'right',255);
    rect(56,143,1328,2,rule);
    draw({text,rect,dot,line,box,link,row,label,note,table,sequence});
    rect(56,866,1328,2,rule);
    text(56,909,'DocuMind',23,theme,true,'left',142);
    text(224,909,summary,21,sub,false,'left',1159);
    pages.push(pic);
  }

  page(1,'both','一次提问，两条回答路径',
    '浏览器只连接 DocuMind。服务端登记同一个问答任务，再按本轮 mode 决定谁负责检索和组织答案。',
    '快速回答看第 07–09 页。智能推理从第 17 页读起。无据判定与授权看第 23–24 页。',
    '第 09 页的 MinimalAgent 和第 17 页的 Keel 会在同一轮先后执行吗？',
    '不会。RagChatService 在加载快速回答历史前先判断 request.agent()。智能推理调用 answerWithAgent() 后直接返回，两边复用知识库与任务设施。',
    {App:'工作区与管理端',RagChatController:'问答接口和模式发现',RagChatService:'execute 选择回答路径',KeelAgentChat:'连接 Keel 并收取结果',Pom:'基础模块与可选模块'},
    ({box,link,row,text,rect,label})=>{
      const top=box(56,180,332,106,'ink','问答工作区','POST /rag/v3/chat',true);
      const task=box(452,180,432,106,'ink','登记任务与消息','按用户和 requestId 去重');
      const fork=box(948,180,436,106,'ink','RagChatService','按本轮 mode 分流');
      row([top,task,fork]);
      const q=box(56,378,375,126,'quick','快速回答  QUICK',['默认模式，问题上限 2,000 码点','可直接对话或仅使用附件'],true);
      const qp=box(488,378,415,126,'quick','RetrievalPipeline',['选库时检索与评估','按需调用 MinimalAgent']);
      const qa=box(960,378,424,126,'quick','组织快速回答',['可选择原文直接回答','生成式知识库答案先做核验']);
      const a=box(56,572,375,126,'agent','智能推理  AGENT',['需启用 Keel 并选择 1–6 个库','问题上限 8,000 码点，可带附件'],true);
      const ap=box(488,572,415,126,'agent','Keel ReAct 循环',['维护会话、安排模型与工具','回调 DocuMind 取证']);
      const aa=box(960,572,424,126,'agent','AgentHooks',['按需用 JEV 补查与纠偏','完成时校验快照和引用']);
      link(fork,q,'quick','b','t',[[1166,331],[243.5,331]]);
      link(fork,a,'agent','r','l',[[1410,233],[1410,538],[31,538],[31,635]]);
      row([q,qp,qa],'quick');row([a,ap,aa],'agent');
      rect(56,749,1328,88,'#F0F4F7','none',10);
      label(80,793,'共用服务');
      text(221,793,'L2-kb 已发布索引    /    PostgreSQL 消息与终态    /    Redis 订阅快照    /    SSE 续传',22);
    });

  page(2,'both','本机部署与 Keel 双向连接',
    '常规构建提供快速回答。启用智能推理要额外装配 L3-agent，并让 Keel 能回调 DocuMind。',
    'GET /api/documind/rag/v3/modes 反映模块装配情况。问答端口、回调和模型可用性需分别核对。',
    '为何打开智能推理选项后仍有可能无法提问？',
    '模式发现只检查 AgentChat 是否存在。检查 Keel 问答服务、回调地址、Agent ID、两套令牌和模型网关。deploy/manage.py 没有代管 Keel。',
    {Manage:'宿主机启动顺序',Compose:'数据库、队列、存储与端口',Config:'端口、模型及配置导入',KeelAgentConfiguration:'条件装配、连接和工具注册',AgentGuide:'构建命令和 Keel 私有配置'},
    ({box,row,link,label,note,text})=>{
      label(56,181,'本机启动    ./deploy/manage.py start');
      row([box(56,217,407,110,'ink','Docker Compose',['PostgreSQL 5433 · Redis 6380','RustFS 9010 · RocketMQ 9876']),
        box(505,217,248,110,'ink','DocReader','gRPC 50051'),
        box(795,217,275,110,'ink','Java 后端','HTTP 9090'),
        box(1112,217,272,110,'ink','Vite 前端','HTTP 5181')]);
      const dm=box(56,420,392,209,'agent','DocuMind  /  L3-agent',['Maven  -Pkeel-agent','设置 keel.hooks.port','发起请求用服务令牌'],true);
      const keel=box(992,420,392,209,'agent','独立的 Keel 服务',['注册 Agent 和回调地址','回调令牌单独配置','独立读取 KEEL_MODEL_KEY']);
      link(dm,keel,'agent',[1,.31],[0,.31]);
      text(720,458,'gRPC 问答  ·  默认 9095',22,'agent',true,'center',496);
      link(keel,dm,'agent',[0,.78],[1,.78]);
      text(720,557,'工具和生命周期回调  ·  示例 9096',22,'agent',true,'center',508);
      note(56,697,640,'quick','快速回答与 JEV',['DocuMind 读取 CHAT_API_KEY。','本机 WorkBuddyAI 网关监听 127.0.0.1:3425。','向量与常规重排使用另外的模型接口。']);
      note(749,697,635,'agent','智能推理的主模型',['Keel 可指向同一网关的 /v1/chat/completions。','本机示例  workbuddy-ai/deepseek-v4.1-flash','跨主机时需配置 TLS 并核对证书。']);
    });

  page(3,'ingest','文件入库与索引发布',
    '上传成功只表示服务已受理。检索按已发布版本读取，暂存的分块还不能用来回答问题。',
    '排查漏召回时先查文档的 processing、版本、启停和生效时间，再追踪这次问答。',
    '重建一份很长的手册时，为什么还能搜到旧版？',
    '重建在独立版本上写入。发布事务切换之前，旧版只要仍启用且在有效期内，就可以继续被检索。下载原件和索引发布是两个状态。',
    {KnowledgeDocumentController:'上传与文档接口',KnowledgeDocumentTaskService:'准备任务和认领',KnowledgeDocumentIndexWriter:'暂存、写入和发布',Config:'向量批次和模型设置',IngestGuide:'故障定位与取消操作'},
    ({box,row,link,label,text,line,note})=>{
      row([box(56,180,285,119,'ink','上传文件',['限流与配额检查','保存原件']),
        box(394,180,285,119,'ink','登记任务',['递增 taskVersion','提交事务消息']),
        box(732,180,285,119,'ink','认领并解析',['核对文档与任务','提取正文及结构']),
        box(1070,180,314,119,'ink','写入暂存版本',['分块、复用或计算向量','复核当前任务'],true)]);
      label(56,369,'文档版本沿时间推进');
      text(1382,369,'示例    版本 3  →  版本 4',21,'pale',false,'right');
      line([[923,393],[923,665]],'gate',false,true);
      text(915,419,'发布事务提交',22,'gate',true,'right');
      text(58,490,'版本 3',23,'ink',true);text(58,601,'版本 4',23,'ink',true);
      box(180,454,718,73,'agent','可检索的旧索引',[],true);
      box(948,454,436,73,'pale','退出当前检索范围');
      const temp=box(180,565,718,73,'gate','构建中，仅供本次任务写入');
      const live=box(948,565,436,73,'agent','新版本可检索',[],true);
      link(temp,live,'agent');
      note(56,701,629,'ink','写入窗口与模型请求分开控制',['每个窗口最多 200 个可索引块。向量批次受','64 条和 64,000 字符限制，一个窗口可分多批。']);
      note(745,701,639,'agent','切换 published_parse_version',['发布时同步更新配置指纹与源文件信息。','任务过期或被取消时，旧任务不能抢占发布。']);
    });

  page(4,'ingest','解析路由与可追溯分块',
    '解析引擎负责拿到正文。切分时可以补充标题或表头帮助检索，引用位置仍要能回到原文。',
    '切分支持 auto、heading、heuristic 和 recursive。按 Unicode 码点记录偏移，避免截断字符。',
    '表格中的一个数值为什么适合带上表头检索？',
    '表头给出量纲和字段含义。检索上下文可以包含这些信息，定位与引用仍需核对原始正文和来源坐标。扫描页能否识别还取决于 OCR 能力和设置。',
    {DocumentExtractor:'按格式与配置选择引擎',PipelinePy:'DocReader 内置解析',DocumentChunkingService:'结构保护与切分',ReaderGuide:'扫描页、OCR 和资源限制'},
    ({box,link,note,table})=>{
      const src=box(56,272,270,125,'ink','解析规则',['文件类型与选项','检查引擎能力'],true);
      const dest=box(1080,272,304,125,'ink','统一解析结果',['正文、表格和图片','保留定位信息']);
      const routes=[['simple','默认文本可在进程内读取'],['builtin','DocReader 按格式提取内容'],['enhanced','需配置外部解析服务']];
      routes.forEach(([title,desc],i)=>{
        const y=167+i*120, r=box(478,y,448,95,i===1?'agent':'pale',title,desc);
        link(src,r,'pale','r','l',i===1?[]:[[400,334.5],[400,y+47.5]]);
        link(r,dest,'pale','r','l',i===1?[]:[[1004,y+47.5],[1004,334.5]]);
      });
      table(56,560,[315,448,565],['分块字段','手册示例','用途'],[
        ['ink','content','超时后最多重试 3 次','核对原句与原文位置'],
        ['agent','contextHeader 等','版本 2  /  重试策略  +  正文','补全语境，帮助检索与阅读'],
      ],62);
      note(56,769,635,'gate','OCR 按需启用','扫描页需可用的识别能力。图片增强有独立开关。');
      note(744,769,640,'ink','父子分块默认关闭','启用后，父块和子块的默认目标分别为 4096 和 384 个码点。');
    });

  page(5,'ingest','资料更新与版本交接',
    '先识别同一份文档的重建，再看两份不同文档的替代关系。两种更新都会影响本轮可以引用的资料。',
    '删除知识库前先清空文档。共享文件的回收还取决于资源绑定，暂停定时同步不会撤回已入库的文档。',
    '数据源定时同步、单文档刷新和文档替代是同一件事吗？',
    '数据源同步按来源和地址查找文档，单文档刷新有自己的调度记录。替代关系由新文档明确指定 supersedesDocId，在首次发布时检查并交接。',
    {KnowledgeDataSourceService:'网页列表和订阅配置',KnowledgeDataSourceWorker:'数据源同步',ScheduleRefreshProcessor:'单文档刷新',DocumentSupersession:'前任与后继的约束',KnowledgeBaseCleanupConsumer:'知识库清理任务'},
    ({box,row,label,table,note})=>{
      label(56,181,'资料到达知识库的三条路径');
      table(56,212,[300,430,598],['入口','调度条件','写入或刷新'],[
        ['ink','本地文件上传','管理员提交一份文件','登记文件、解析配置和分块任务'],
        ['ink','网页列表与 RSS / Atom','创建时排队首次同步','网页列表最多 50 个地址，订阅仅 1 个地址'],
        ['ink','单文档刷新','检查刷新时间与任务锁','按文档记录执行，单独跟踪成功与失败'],
      ],65);
      label(56,516,'替代示例    文档 B 的 supersedesDocId 指向文档 A');
      row([box(56,553,293,113,'ink','A 当前可用','仍受有效期限制'),
        box(397,553,293,113,'gate','B 尚未发布','准备正文和新索引'),
        box(738,553,294,113,'gate','首次发布 B','校验前任与后继'),
        box(1080,553,304,113,'agent','完成交接','按当前状态检索',true)]);
      note(56,734,629,'pale','同一文档重建',['只切换该文档的发布版本。','版本号和文档 ID 分别表示两件事。']);
      note(742,734,642,'agent','提问与发布答案前',['检查可见范围、文档状态、分块启停与时间。','曾经引用过的资料仍需按当前状态重新核实。']);
    });

  page(6,'ingest','事务消息、认领与过期任务',
    '文档受理、消息可见和索引发布是三个时点。任务版本贯穿整个过程。',
    '回查核对 taskId、docId、taskVersion。重型解析与模型请求放在受理事务之外。',
    '消息被重复投递时，消费者能直接再次发布这批分块吗？',
    '不能。回查用于判断半消息对应的本地任务是否成立。消费者还要认领当前版本，写入和发布时继续核对文档及任务。图片增强与知识库清理各用独立主题。',
    {DelegatingTransactionListener:'分发本地事务与回查',KnowledgeDocumentChunkTransactionChecker:'匹配任务、文档和版本',KnowledgeDocumentChunkConsumer:'分块消息消费',KnowledgeDocumentTaskService:'当前任务认领',ImageEnrichmentService:'可选图片任务'},
    ({sequence,note})=>{
      sequence([['文档服务','ink'],['RocketMQ','ink'],['分块消费者','ink'],['PostgreSQL','agent']],[
        [0,1,'发送半消息'],
        [1,0,'执行本地事务','ink',true],
        [0,3,'保存文档与任务记录，提交本地事务','agent'],
        [0,1,'确认提交或回滚','ink'],
        [1,0,'状态未决时发起回查','gate',true],
        [1,2,'投递已提交的消息','ink'],
        [2,3,'核对当前版本并认领','agent'],
        [2,3,'完成索引后复核并发布','agent']
      ],165,687);
      note(56,731,620,'warn','已取消或被新任务取代',['旧事件不能发布。排查时保留任务 ID 和版本，','同时检查错误阶段及是否仍在等待消费。']);
      note(735,731,649,'gate','可选的后续任务',['图片增强、摘要、标签和问题生成按配置启动。','本机模板默认关闭这些增强项。']);
    });

  page(7,'quick','快速回答如何选择输出',
    '这里跟踪选了知识库的一轮 QUICK。检索完成后，服务会依据证据质量、上下文和核验能力选择输出。',
    'JEV 候选选择失败时可以继续生成。来源失效时隐藏未经确认的正文，无据判定见第 23 页。',
    '为什么有些快速回答的链路中没有普通回答模型生成正文的记录？',
    '符合直接回答条件时，JEV 只选择候选 ID。DocuMind 从快照组装连续原文和引用并复核来源，追踪标识为 jev-direct。核验服务不可用时的检索摘录是另一条路径。',
    {RagChatService:'execute 与 showRetrievedText',JevQuickAnswerService:'候选准备和选中条件',GroundingService:'草稿核验与弱证据复查',RetrievalPipeline:'检索轮次与停止原因',RetrievalGuide:'检索失败定位'},
    ({box,link,row,text,note})=>{
      const a=box(56,174,294,113,'quick','QUICK',['载入本地历史','读取本轮附件'],true);
      const b=box(400,174,294,113,'quick','准备查询',['补全指代与术语','确定检索范围']);
      const c=box(744,174,294,113,'quick','查找证据',['首轮、扩展、补查','见第 08–09 页']);
      const d=box(1088,174,296,113,'quick','形成快照',['核对可见片段','检查诊断状态']);
      row([a,b,c,d],'quick');
      const choose=box(56,391,382,134,'quick','JEV 直接选择',['简单问题，证据充分且完整','无历史、摘要和本轮附件']);
      const gen=box(529,391,382,134,'quick','普通生成',['模型按快照起草答案','服务端暂存完整正文']);
      const unavailable=box(1002,391,382,134,'gate','核验服务不可用',['现有原文仍可见','且本轮没有附件']);
      link(d,choose,'quick',[.32,1],'t',[[1182.72,316],[247,316]]);
      link(d,unavailable,'gate',[.7,1],[293.2/382,0]);
      link(d,gen,'quick','b','t',[[1236,341],[720,341]]);
      link(choose,gen,'pale');
      text(484,432,'未选',18,'pale',true,'center',75);
      const chosen=box(56,600,382,117,'quick','原文直答',['最多 4 个候选，置信度 ≥ 0.80','单一有效引用并复核来源'],true);
      const checked=box(529,600,382,117,'quick','GROUNDING',['核对主张、引用与资料状态','支持的部分才发布'],true);
      const excerpts=box(1002,600,382,117,'gate','标记为检索摘录',['最多 3 条，每条至多 600 字符','隐藏生成草稿']);
      link(choose,chosen,'quick','b','t');link(gen,checked,'quick','b','t');link(unavailable,excerpts,'gate','b','t');
      note(56,767,1328,'warn','空快照另行判断','有附件时可转为附件回答。无附件时核对实际查询、停止原因和通道降级，空列表本身不足以许可通用回答。');
    });

  page(8,'both','混合召回与两套重排策略',
    '从同一份索引取得候选，快速回答与智能推理对候选的筛选不同。通过排序仍需进入快照才能成为可见证据。',
    '示例    同一片段在向量和关键词通道都排第 1，默认融合贡献为 0.7 / 61 + 0.3 / 61。',
    '智能推理已经使用 JEV，为什么一次 search 仍会调用常规重排模型？',
    'searchFresh 跳过候选级 JEV 重排，把 JEV 留给证据路由和答案检查。常规重排仍会参与，失效时可使用本地词项和融合排序。原始 BM25 排名分数不能当作事实可信度。',
    {ParallelRecall:'并行召回与通道结果',PgKnowledgeVectorSearchService:'向量检索与范围限定',KnowledgeChunkMapper:'数据库关键词与分块查询',RagRetrievalService:'融合、重排与语义保底',RetrievalPipeline:'searchFresh 的入口'},
    ({box,link,table,note})=>{
      const source=box(56,232,284,128,'ink','限定搜索范围',['知识库、已发布版本','启停与生效时间'],true);
      const vec=box(434,163,432,110,'quick','向量召回  /  pgvector','BGE-M3 生成 1,024 维向量');
      const kw=box(434,318,432,110,'ink','关键词召回  /  pg_search','专名、版本与字面条件');
      const merge=box(965,228,419,135,'ink','按名次加权融合',['RRF  ·  k = 60','向量 0.7，关键词 0.3']);
      link(source,vec,'quick','r','l',[[385,296],[385,218]]);
      link(source,kw,'ink','r','l',[[385,296],[385,373]]);
      link(vec,merge,'quick','r','l',[[911,218],[911,295.5]]);
      link(kw,merge,'ink','r','l',[[911,373],[911,295.5]]);
      table(56,468,[295,527,506],['检索路径','候选如何排序','发生降级或候选不足时'],[
        ['quick','快速回答  /  首轮','QUICK 优先按融合名次选择','按质量判定是否扩大召回'],
        ['quick','快速回答  /  扩展','优先用 JEV 评估候选，失败再试常规重排','常规重排也不可用时保留融合顺序'],
        ['agent','智能推理  /  取证','searchFresh 跳过候选级 JEV，可用常规重排','按条件保护精确命中与纯语义候选'],
      ],65);
      note(56,766,1328,'agent','检索模式决定通道','semantic 只走向量召回。keyword 走词法检索，索引不可用时可改查混合通道。智能推理多跳示例见第 20 页。');
    });

  page(9,'quick','MinimalAgent 如何决定继续补查',
    'MinimalAgent 在快速回答进程内运行。先用已有查询取证，再视覆盖缺口和资源压力安排新查询或精读。',
    '固定查询或关闭 JEV 时走 STANDARD。关闭动态补查也只做标准检索。Keel 的工具循环另见第 17 页。',
    '关闭 minimal-agent-enabled 后，为什么追踪里仍可能出现 PLAN_SEARCH？',
    '第 0 步先规划一批问题。该开关限制后续的工具循环，初始规划仍受证据质量和资源压力约束。检索阶段的 QUICK 与接口 mode=QUICK 需要分开理解。',
    {RetrievalPipeline:'execute、refine 和停止原因',MinimalAgent:'规划与工具动作',RagChatProperties:'步数和阈值默认值',ResourceLimiter:'资源使用率'},
    ({box,link,row,text,table})=>{
      const q=box(56,184,313,118,'quick','QUICK 初查',['优先用融合顺序','先看统计信号'],true);
      const ex=box(541,184,360,118,'quick','EXPAND 扩展',['加深候选并尝试重排','按需判断快照是否充分']);
      const done=box(1070,184,314,118,'quick','返回当前快照',['充分时停止取证','随后选择回答路径'],true);
      link(q,ex,'quick');link(ex,done,'quick');
      text(454,215,'需要扩展',20,'quick',true,'center',155);
      text(986,215,'证据充分',20,'quick',true,'center',145);
      const plan=box(56,430,313,123,'ink','PLAN_SEARCH',['第 0 步找缺口','可拆成多个查询']);
      const refine=box(541,430,360,123,'ink','SEARCH 或 READ',['初始规划外默认最多 4 步','每步最多精读 3 个片段']);
      const stop=box(1070,430,314,123,'gate','FINISH 或停查',['充分、重复、无进展','高度重叠或达到上限']);
      link(q,done,'quick','t','t',[[212.5,158],[1227,158]]);
      link(q,plan,'gate','b','t',[],true);
      text(232,365,'可跳过扩展',19,'gate',true,'left',203);
      link(ex,plan,'ink','b',[.85,0],[[721,393],[322.05,393]]);
      text(735,350,'仍缺证且允许规划',20,'ink',true);
      row([plan,refine,stop],'ink');
      link(stop,done,'gate','t','b');
      table(56,599,[268,453,607],['当前最高资源压力','允许安排的规划','查询与停止条件'],[
        ['quick','低于 60%','第 0 步和启用的后续工具','每批最多 3 个查询，仍受配置上限约束'],
        ['gate','60% 至不足 85%','只允许初始规划','每批最多 2 个查询，后续工具停用'],
        ['warn','达到 85%','跳过规划和工具','不取消已完成的检索，记录 LOAD_LIMIT'],
      ],60);
    });

  page(10,'both','从候选片段到可引用的证据',
    '候选命中只说明检索找到了文字。核对回答时需要检查模型最终可见的原文、编号和快照。',
    '这些数字限定证据组装。分词估算、序列化字节与模型窗口各自起作用，不能用字符上限推算实际输入。',
    '前五名中已经有正确段落，为什么还是可能缺失答案？',
    '父块折叠、来源状态、片段截取和输入预算都会改变可见内容。快速回答核对 PROMPT，智能推理核对本轮 AGENT 记录和工具返回，逐字检查限定条件。',
    {EvidenceBuilder:'证据组装和预算扣减',EvidenceSnapshot:'上下文、引用与指纹',RagPromptBuilder:'快速回答输入预算',AgentEvidence:'智能推理的追加和快照',AgentHooks:'初始上下文与工具结果'},
    ({box,row,table,note})=>{
      row([box(56,183,292,126,'pale','召回命中',['文档与分块标识','原文位置']),
        box(399,183,292,126,'ink','筛选与裁剪',['核查可见范围','折叠和分配预算']),
        box(742,183,292,126,'ink','EvidenceSnapshot',['可见正文与引用','snapshotId'],true),
        box(1085,183,299,126,'ink','引用与复核',['按当前来源编号','对照支持的主张'])]);
      table(56,363,[289,475,564],['本机默认值','快速回答  QUICK','智能推理  AGENT'],[
        ['ink','选择数量','默认 topK 为 8','初查最多 8 段，按新增顺序累计至 56 段'],
        ['ink','正文与估算 token','24,000 码点  /  8,192 token','400,000 码点  /  150,000 token'],
        ['ink','输入字节预算','65,536 字节，含请求开销','构造智能推理快照时限 600,000 字节'],
        ['ink','证据更新','随补查和来源变化重新生成快照','跨工具追加，保持原有来源序号稳定'],
      ],62);
      note(56,719,626,'quick','快速回答核对最后一轮',['生成前确认引用对应的 snapshotId。','直接回答选择的是快照中的连续原文。']);
      note(742,719,642,'agent','Keel 另受工具与模型上限约束',['工具单次输出至多 36,000 字符，每段至多 8,000。','工具追加的正文随结果进入下一轮上下文。']);
    });

  page(11,'both','一段会话里的两种记忆',
    '会话界面可以逐轮切换模式。任务、用户消息和助手消息在本地保存，生成时两条路径读取的背景有区别。',
    '历史和记忆用于理解指代。上一轮的来源编号不会自动成为本轮事实依据，带附件时禁止通用兜底。',
    '上一轮在快速回答里讨论了某份合同，切换智能推理后只问“它何时生效”是否可靠？',
    '不要假定 Keel 拥有此前全部快速回答历史。补足合同名称或重新指定资料，智能推理仍须选库并从本轮证据核实日期。已发送附件不能再次绑定到新消息。',
    {RagChatRequest:'两种模式的请求约束',RagHistoryStore:'本地近期历史',AsyncConversationSummaryDispatcher:'较早消息的摘要',ChatAttachmentService:'文件检查与绑定',AgentAttachments:'智能推理的附件准备',AgentStore:'Keel 会话关联'},
    ({box,link,table,note})=>{
      const local=box(56,262,333,133,'ink','DocuMind 会话',['conversationId','按轮选择 mode'],true);
      const q=box(532,173,380,125,'quick','快速回答  QUICK',['近期最多 8 轮、4,000 字符','已有摘要上限 1,600 字符']);
      const a=box(532,358,380,125,'agent','智能推理  AGENT',['按用户与会话绑定 Keel','从历史识别所指对象']);
      const first=box(1010,173,374,125,'quick','按资料分流',['无资料时需 directChat=true','还可仅用附件或查知识库']);
      const second=box(1010,358,374,125,'agent','调用工具核实',['要求 1–6 个知识库','可携带本轮附件']);
      link(local,q,'quick','r','l',[[458,328.5],[458,235.5]]);
      link(local,a,'agent','r','l',[[458,328.5],[458,420.5]]);
      link(q,first,'quick');link(a,second,'agent');
      table(56,534,[240,544,544],['附件','绑定之前','进入本轮'],[
        ['ink','文档','最多 5 个不同附件，每个文件最多 50 MiB','检查归属、就绪、未过期和未绑定，按文件名引用'],
        ['ink','图片','单张最多 10 MiB，合计最多 20 MiB','需可用的视觉模型，多图按匹配的文件名核对'],
      ],67);
      note(56,767,1328,'gate','引用范围','上传附件不会把文件自动写入知识库。仅引用附件时，发布的知识库来源列表为空。');
    });

  page(12,'both','断线接管与推理任务的生命周期',
    '生成权留在原执行节点，重新连接只转移订阅。两种模式都通过 DocuMind 的问答任务返回进度与结果。',
    'HTTP 409 且返回 RAG_REQUEST_EXISTS 时续传已有任务。429 时按 Retry-After 退避。默认断线宽限 60 秒。',
    '浏览器连到节点 B 后，B 会再向 Keel 发起一次 query 吗？',
    '不会。B 接管订阅、同步快照。若执行节点失联，任务可标为 FAILED / OWNER_LOST，保留可恢复文本。接管订阅不能恢复已经丢失的模型执行。',
    {ChatTaskService:'用户与 requestId 去重',ChatTaskCluster:'租约、快照与订阅接管',RagChatService:'生成、停止及终态',KeelAgentChat:'转交取消与中断工作线程',Stream:'前端事件处理',Verify:'隔离环境的双实例验证'},
    ({sequence,note})=>{
      sequence([['浏览器','ink'],['执行节点 A','quick'],['Redis 与数据库','ink'],['订阅节点 B','agent']],[
        [0,1,'POST /rag/v3/chat','quick'],
        [1,2,'登记任务及对应消息','quick'],
        [1,0,'meta  ·  taskId 与会话','quick',true],
        [1,2,'同步活动快照与租约','quick'],
        [0,3,'断线后 GET /rag/v3/resume?taskId=…','agent'],
        [3,2,'接管并读取快照','agent'],
        [2,1,'旧订阅收到 replaced','gate',true],
        [3,0,'从最新状态继续推送，完成后可回放持久化终态','agent',true]
      ],165,690);
      note(56,735,637,'quick','执行节点继续生成',['活动快照约每 200 毫秒同步，租约约每 2 秒更新。','任务整体默认超时 300 秒。']);
      note(746,735,638,'agent','主动停止  POST /rag/v3/stop',['智能推理取消进行中的视觉请求及已知的 Keel run。','终态后不再向助手消息追加正文。']);
    });

  page(13,'ops','模型调用与资源调度',
    '问答任务入口与各资源池独立限流。单个问题可能同时占用多种资源。',
    'Keel 的生成模型由独立进程配置。DocuMind 的生成资源池不能代表 Keel 进程的模型并发上限。',
    '为什么一条 AGENT 追踪里有多个 JEV 判定，但不能把所有记录都算成网关请求？',
    'GAP_LOOKUP 是本地决策。结构拒绝、预算不足和服务不可用也可能留下判定记录。核对类型、状态与实际请求，不能只数 jevDecisions 的条目。',
    {Config:'本机资源上限与网关',ResourceLimiter:'独立的资源许可与等待',DynamicEmbeddingBatcher:'查询向量的批处理',JevDecisionClient:'判定请求与协议',JevRouter:'Agent 判定预算和时限'},
    ({box,label,note,table,row})=>{
      label(56,182,'单个 DocuMind JVM    /    本机部署值');
      const q=box(56,225,305,128,'ink','任务入口',['最多 8 个任务并发','默认排队上限 16'],true);
      const gate=box(428,225,419,128,'ink','按操作申请资源许可',['每个池可再等待 16 个调用','申请许可最长等待 30 秒']);
      const pools=box(914,225,470,128,'ink','四个独立资源池',['数据库 16    /    向量 8','JEV 8    /    生成 8']);
      row([q,gate,pools]);
      table(56,410,[273,481,574],['请求类型','合并与复用','需要核对的限制'],[
        ['ink','在线向量','同一请求内可复用同模型查询向量','跨请求默认按用户和模型隔离，按调度窗口合批'],
        ['quick','候选重排','本机 JEV 可一次评估同题的多段材料','openai-chat 不合并多题，批量大小配置为 20'],
        ['agent','智能推理','跳过工具检索的候选级 JEV 重排','判定预算每轮默认 6 次，部分阶段只做本地检查']
      ],72);
      note(56,748,640,'quick','DocuMind 进程','快速回答与 JEV 共用本机网关和 CHAT_API_KEY。');
      note(749,748,635,'agent','Keel 进程','KEEL_MODEL、模型地址和密钥须独立提供。');
    });

  page(14,'ops','身份、审计与配置生效',
    '修改模型参数涉及管理员权限、共享草稿和一次后端重启。以下是本机通过 manage.py 启动时的行为。',
    '配置更新可能中断上传和问答。存活探针只确认进程就绪，模型连通性、回调和引用质量需要另行核对。',
    '为什么管理员已经保存新模型参数，问答仍在使用原值？',
    '保存只更新共享草稿。应用时检查版本并由 supervisor 重启 Java 后端。若存活检查失败会恢复上版。Keel 生成模型还需检查独立进程的环境变量。',
    {SaTokenConfig:'登录态和放行路径',SettingsController:'管理员设置与版本请求',RuntimeSettings:'草稿和生效覆盖项',Supervisor:'重启、探针和回滚',BizChangeLogRecordService:'系统变更记录'},
    ({box,row,link,label,note})=>{
      const draft=box(1036,169,348,112,'ink','保存共享草稿',['pending.json','运行值保持不变']);
      row([box(56,169,376,112,'ink','登录与身份校验',['POST /auth/login','Authorization 原值']),
        box(534,169,376,112,'ink','管理员与版本检查',['读取系统设置','冲突时刷新再编辑']),
        draft]);
      label(56,320,'申请应用后    /    supervisor.py');
      const start=box(56,439,315,121,'ink','切换配置',['保留上版配置','重启 Java 后端'],true);
      const check=box(460,439,400,121,'gate','75 秒内就绪？',['检查 /health/live','同时观察进程是否提前退出']);
      const live=box(994,351,390,117,'agent','新配置生效',['保留 active.json','核对变更记录和业务链路']);
      const fail=box(994,531,390,117,'warn','超时或提前退出',['恢复上一版配置','保留草稿以便修改']);
      link(draft,start,'ink','b','t',[[1210,302],[902,302],[902,370],[213.5,370]]);
      link(start,check);
      link(check,live,'agent','r','l',[[927,499.5],[927,409.5]]);
      link(check,fail,'warn','r','l',[[927,499.5],[927,589.5]]);
      note(56,714,648,'ink','审计时区分操作者和生效状态',['以管理员身份查看变更记录、配置版本与实际配置。','撤回草稿会丢弃当前全部待应用项。']);
      note(746,714,638,'gate','配置边界',['直接启动 JAR 时管理页只读。更换向量模型、','变更索引维度和修改 Keel 服务需另行处理。']);
    });

  page(15,'ops','从一条追踪定位检索与回答错误',
    '先用 taskId 找到请求，再按 traceId 检查实际经过的阶段。快速回答与智能推理保留的证据记录不同。',
    '管理员的 /replay 按当前配置重新检索，可能调用模型。回放不能还原当时的会话、负载或 Keel 工具轨迹。',
    '原文已经出现在本轮 sent 里，答案却把建议写成决定。应该先增加检索候选吗？',
    '先核对限定词、主语、时间和引用归属。智能推理还要核对工具记录、审核结论与最终发布状态。确认召回确实缺失后，再考虑通过独立留出集验证反馈索引。',
    {RagTraceRecorder:'任务节点和耗时',RagChatService:'两种模式的追踪字段',RetrievalFeedbackController:'回放、草稿与发布',RetrievalMemoryService:'自动学习和回归检查',Replay:'标注样本回放工具',Feedback:'反馈操作边界'},
    ({box,row,table,label})=>{
      label(56,180,'快速回答    /    普通知识库生成路径','quick');
      row([box(56,214,378,113,'quick','RETRIEVAL',['rounds 与 stopReason','候选在哪一轮消失？']),
        box(531,214,378,113,'quick','PROMPT',['snapshotId 与 sent','关键限定词是否仍可见？']),
        box(1006,214,378,113,'quick','GROUNDING',['evidenceState','哪些断言通过核验？'])],'quick');
      label(56,393,'智能推理    /    从 AGENT 节点读取','agent');
      row([box(56,427,378,113,'agent','runs 与 tools',['对应哪次运行？','各次搜索和精读是否成功？']),
        box(531,427,378,113,'agent','jev 与 jevDecisions',['首判和后续判定','是否触发补查或改答？']),
        box(1006,427,378,113,'agent','snapshotId 与 sent',['最终来源和 evidenceState','区分发布状态与审核结论'])],'agent');
      table(56,598,[297,514,517],['观察到的缺口','优先核对','下一步'],[
        ['gate','证据未出现','版本、检索范围、召回、融合与重排','回放定位后预览草稿，用留出集检查回归'],
        ['ink','证据齐全却误读','来源编号、语义限定、审核与纠偏记录','先复核生成和发布分支，保留原始任务记录']
      ],71);
    });

  page(16,'eval','DM200 两种模式的正式归档',
    '固定 200 题，共用 24,265 条原始语料。检索与有据正确按 180 道可回答题计算，无答案题另列。',
    '两轮的并发、运行时间和检索预算不同。图示沿用归档的分位数口径，耗时仅供参考。',
    '为什么智能推理前五召回较低，有据正确却多 5 题？',
    '前五召回只衡量前五条结果。智能推理可以追加查询和精读，全部证据覆盖更高。汇总指标不能证明因果，归因要回到逐题证据、回答与失败记录。',
    {EvalGuide:'正式成绩、并发和分位数口径',Run:'问答执行和失败记录',Measure:'证据与排名指标',Judge:'判分输入与规则',Report:'通用报告的分位数和配对对比'},
    ({text,rect,label,table})=>{
      label(56,184,'有据正确    /    分母 180');
      for(const [i,title,count,fg] of [[0,'快速回答',153,'#184FA8'],[1,'智能推理',158,'#006D62']]){
        const y=246+i*66;
        text(56,y,title,23,fg,true);
        rect(224,y-16,878,32,'#E8EEF2','none',5);
        rect(224,y-16,878*count/180,32,fg,'none',5);
        text(1384,y,count+' / 180    '+(100*count/180).toFixed(2)+'%',25,fg,true,'right',256);
      }
      table(56,371,[292,224,254,261,297],['封盘指标','前五召回','前五完整命中','全部证据覆盖','无答案题中无据断言'],[
        ['quick','快速回答','85.74%','72.78%','90.23%','5 / 20'],
        ['agent','智能推理','80.60%','67.78%','94.40%','0 / 20']
      ],57);
      table(56,575,[292,224,254,261,297],['成功请求耗时','并发','平均','P50','P95'],[
        ['quick','快速回答','2','14.64 秒','7.83 秒','40.72 秒'],
        ['agent','智能推理','4','19.23 秒','14.47 秒','49.95 秒']
      ],57);
      text(56,805,'含重试共发出 206 次和 204 次问答请求。智能推理采用封盘报告的 P50 与 P95，通用脚本的取位方式有差异。',21,'pale');
    });

  page(17,'agent','Keel 智能推理的完整调用链',
    '用户选择 AGENT 后，DocuMind 打开一次推理任务。Keel 管理 ReAct 循环，DocuMind 通过回调提供证据和校验。',
    'Keel 返回 SUCCESS 后还要核对 runId 与批准正文的摘要。只有本轮通过交接检查的结果才能交给问答服务。',
    '为什么执行 Keel 查询后，不能直接把返回的字符串流式发给浏览器？',
    '执行中只转发进度。KeelAgentChat.verified 重新读取本轮任务，对照 runId 和 approved 摘要。RagChatService 还要处理证据状态、引用、附件与策略，最后才发送正文。',
    {RagChatService:'answerWithAgent 入口与发布',KeelAgentChat:'query、progress 与 verified',KeelAgentConfiguration:'注册生命周期及工具回调',AgentHooks:'start、context、afterLlm 与 finish',AgentStore:'保存本轮回调状态'},
    ({sequence,note,box})=>{
      sequence([['DocuMind 问答服务','ink'],['Keel 推理循环','agent'],['DocuMind 回调','ink']],[
        [0,1,'绑定会话，发送 query 与 taskId','agent'],
        [1,2,'OnRunStart  ·  核对身份，准备初查和工具','agent'],
        [1,2,'BuildContext  ·  装入本轮证据和附件','agent'],
        [1,2,'模型返回后调用 AfterLLM，检查工具或草稿','agent'],
        [1,2,'需要工具时调用 ExecuteTool','quick'],
        [2,1,'返回新原文或纠偏提示，继续构造上下文','quick',true],
        [1,2,'准备结束时调用 FinalizeAnswer','agent'],
        [2,1,'保存来源、状态和批准摘要，交回最终文本','agent',true],
        [1,0,'返回 run 结果，问答服务复查后发布','agent',true]
      ],163,724);
      box(323,340,352,191,'pale','Keel 返回的事件',['accepted / meta 记录 runId','progress 转换成界面阶段','result 交给 verified 检查']);
      note(56,758,630,'quick','循环部分','上下文、模型、工具可以反复执行，也可以首步交稿。');
      note(744,758,640,'agent','交给前端','推理阶段展示进度，内部草稿不会直接成为聊天正文。');
    });

  page(18,'agent','会话绑定、记忆与单轮任务',
    '会话可以跨轮复用。工具结果、证据和审核记录跟随本轮 taskId，回调必须属于匹配的用户、会话和运行。',
    '首次初始化会话使用 Redis 锁并在持锁后重读。当用户删除会话或绑定发生变化时，条件更新避免覆盖其他请求。',
    '为什么仍在同一个聊天窗口，下一轮却要重新检索原文？',
    't_conversation 复用的是 Keel 会话标识。每轮都会创建带截止时间的 AgentTask。记忆帮助理解背景与偏好，事实仍需本轮可见证据或附件支持。',
    {AgentStore:'session、open、forHook、save、close',AgentTask:'本轮证据与判定状态',KeelAgentChat:'创建会话、校验结果与清理',AgentHooks:'记忆约束及上下文重用',AgentAttachments:'视觉与文件上下文'},
    ({box,link,row,label,note,text})=>{
      label(56,182,'跨轮保留    /    PostgreSQL 的 t_conversation 与 Keel 会话','agent');
      const session=box(56,216,362,124,'agent','核实会话归属',['当前用户、会话未删除','读取已有 Agent 绑定']);
      const create=box(535,216,370,124,'agent','无匹配绑定时',['加锁后再次读取','必要时 createSession']);
      const bind=box(1022,216,362,124,'agent','复用或写入绑定',['agent_id','agent_session_id'],true);
      row([session,create,bind],'agent');
      link(session,bind,'agent','b','b',[[237,397],[1203,397]],true);
      text(720,375,'同一 Agent 已有绑定时直接复用',20,'agent',true,'center',550);
      label(56,455,'仅限本轮    /    Redis 的 AgentTask');
      row([box(56,492,293,121,'ink','open',['taskId 唯一','TTL 取剩余任务时间']),
        box(397,492,293,121,'ink','forHook',['核实用户与会话','首轮绑定 runId']),
        box(738,492,294,121,'ink','save',['比较旧值再更新','拒绝并发覆盖']),
        box(1080,492,304,121,'ink','close',['执行结束后清除','异常残留由 TTL 回收'])]);
      note(56,685,650,'agent','长期记忆的边界',['仅当用户本轮明确要求记住偏好或约束时，','才可使用 Keel 内置的 propose_memory。','不从历史、附件或检索片段提取记忆提案。']);
      note(746,685,638,'gate','上下文怎样复用',['首步封装问题、附件与初始证据。有工具历史且','初始证据仍在时复用首步内容，新增原文随工具','结果追加。后续回调必须匹配当前 runId。']);
    });

  page(19,'agent','七个回调工具怎样配合',
    'Keel 提出工具请求，AfterLLM 校正名称、参数与可合并的搜索。ExecuteTool 按当前任务和知识库范围执行。',
    '批量检索在一个 DocuMind 回调内并发读取，再按稳定顺序更新来源。propose_memory 另由 Keel 提供。',
    '为什么多个 search 有时合并成 search_batch，有时按原请求执行？',
    '自动合并要求 2–4 个单行搜索，均为 hybrid 或均为 semantic，limit 一致且有效，有初始线索并有足够位置保留各自的接纳额度。精读和其他混合工具不会这样合并。',
    {KeelAgentConfiguration:'服务端注册的七个工具',AgentHooks:'参数清理和 combineSearches',AgentEvidence:'查询、精读与新增片段',AgentSources:'文档句柄、关键词和图谱范围'},
    ({table,note})=>{
      table(56,174,[330,453,545],['工具','输入与定位方式','返回与约束'],[
        ['agent','search','单个查询，默认 hybrid','可选 semantic 或 keyword，最多接纳 4 段'],
        ['agent','search_batch','1–4 个独立查询，每行一个','并行读取，按查询顺序轮流接纳，见第 20 页'],
        ['ink','list_documents','列出可见文档，默认 30 份','返回 doc:// 句柄、名称和摘要等信息'],
        ['ink','read_document','按文档句柄定位正文','只在当前可用文档中精读'],
        ['ink','read','已有来源编号，context 取 1–4','补读相邻段落，或用 focus 在同一文档定位'],
        ['ink','query_knowledge_graph','从知识库图谱查关联线索','依赖图谱能力，最终结论仍要核对可见原文'],
        ['gate','assess','请求本地证据状态或读取纠偏提示','本身不会增加检索轮数，也不会制造新依据'],
      ],66);
      note(56,749,637,'agent','候选数与采用数分别计算','搜索的 limit 默认 8，范围 1–20。只追加合格的新片段。');
      note(746,749,638,'warn','工具异常','取消会向上传递，其他运行时异常返回可识别的工具错误。');
    });

  page(20,'agent','多跳检索如何保留前一跳',
    '示例问题    新版请求超时后，比旧版多重试几次？先定位两个版本，再分别核实数字和适用条件。',
    '正常批次每条最多 3 段，3–4 条时每条最多 2 段，整批最多 8 段。满足扩大条件时每条最多 4 段。',
    '两次查询都命中了同一份总览，怎样防止它占满下一跳的证据位置？',
    'searchFresh 参考已选片段，接纳时还检查重复内容与容量。按查询轮流追加。已有向量查询、有初始线索且仍有后续空间时，纯语义或覆盖度、充分性未通过的批次可扩大接纳量。',
    {AgentEvidence:'batchBudget、searchBatch 与接纳',RetrievalPipeline:'按查询独立获取新片段',RagRetrievalService:'精确名称保护和向量保底',AgentTask:'查询去重及本轮状态'},
    ({box,link,label,text,note,rect})=>{
      const first=box(56,251,330,144,'agent','初查最多 8 段',['[来源1]  版本总览','列出 V1 与 V2 手册'],true);
      const old=box(518,173,400,115,'agent','子查询 A  /  V1 超时重试',['旧版手册','同类请求最多重试 1 次']);
      const cur=box(518,356,400,115,'agent','子查询 B  /  V2 超时重试',['新版手册','同类请求最多重试 3 次']);
      const next=box(1052,251,332,144,'agent','按轮次交替追加',['跳过重复和不可见片段','已编号的原文保留位置']);
      link(first,old,'agent','r','l',[[454,323],[454,230.5]]);
      link(first,cur,'agent','r','l',[[454,323],[454,413.5]]);
      link(old,next,'agent','r','l',[[983,230.5],[983,323]]);
      link(cur,next,'agent','r','l',[[983,413.5],[983,323]]);
      text(718,322,'search_batch  ·  整批共用至多 35 秒',20,'agent',true,'center',489);
      rect(56,512,1328,104,'#E5F6F1','none',10);
      label(82,545,'本轮可见证据','agent');
      text(82,583,'[来源1] 总览       [来源2] 旧版条款       [来源3] 新版条款',21);
      text(777,563,'新版比旧版多重试 2 次（3 − 1）[来源3][来源2]',23,'agent',true,'left',583);
      note(56,672,640,'gate','重排低分时仍有条件保留',['少量结果时最多补回一条精确名称命中。','纯语义重排仍为空时，保留距离最近的合格命中。','本机保底距离上限 0.35，设为 0 时关闭。']);
      note(743,672,641,'ink','什么时候停止接受新搜索',['已记录 56 段、检索达到 9 轮或连续 3 轮无进展。','批次共享回调和任务剩余时间，部分查询超时','仍可保留已完成的结果，并标记检索异常。']);
    });

  page(21,'agent','JEV 何时首判，何时要求补查',
    '每轮智能推理默认共享 6 次 JEV 判定预算。先确定有没有可用证据，再决定是否值得花一次远端调用。',
    'INTAKE 单次上限 12 秒，NEXT_SEARCH 至多 1 次、上限 3.5 秒。实际时限还受任务和回调剩余时间约束。',
    '首步没调用工具就交稿一定要补查吗？',
    '不一定。首判需明确建议检索或精读，置信度、动作概率和线索分数至少 0.80，充分性与覆盖度均低于 0.80。还要核对原问题中的缺口、可见来源、时间与快照。初查为空后改查语义通道另有条件。',
    {JevRouter:'prepare、shouldCheckSearch 与 checkSearch',JevDecisionPolicy:'首判、缺口与动作阈值',AgentHooks:'AfterLLM 与 requestGapLookup',AgentTask:'每轮共享判定预算',AgentEvidence:'初查和补读'},
    ({box,row,label,note,table})=>{
      const intake=box(56,179,342,142,'agent','INTAKE',['无附件且剩余 ≥ 2.5 秒','先尝试初查，再按需首判'],true);
      const verdict=box(514,179,401,142,'agent','判断证据适用性',['覆盖、充分、一致、匹配问题','空结果或不可用时记状态']);
      const proposal=box(1031,179,353,142,'agent','给出下一步方向',['ANSWER_CANDIDATE','RESEARCH 或 DEEP_READ']);
      row([intake,verdict,proposal],'agent');
      label(56,383,'AfterLLM 根据模型提议分支');
      table(56,412,[312,479,537],['模型交回的内容','关键条件','后续动作'],[
        ['gate','首步零工具草稿','无附件，有线索和明确缺口，证据版本未变','GAP_LOOKUP 按原问题片段搜索或按编号精读'],
        ['gate','首次混合检索为空','无附件，未做同题语义检索且仍能补查','可改用原问题做一次语义检索，避免过早拒答'],
        ['agent','继续提出搜索','已有工具结果、证据新增、预算有余量','NEXT_SEARCH 决定继续、作答或报告缺口'],
        ['ink','准备结束的草稿','没有先执行补查，符合审核与时间要求','核对结构、引用与误读，转第 22 页'],
      ],54);
      note(56,737,632,'gate','强制补查有上限',['须有超过 25 秒余量，并满足轮数和进度限制。','按片段补查时，须逐字匹配问题中的 4–96 个字符。']);
      note(745,737,639,'agent','GAP_LOOKUP 属于本地决策',['记录自身耗时为 0，工具执行与再次生成仍有成本。','本轮发出后不再重复强制检索或继续检索判定。']);
    });

  page(22,'agent','草稿纠偏与最终发布检查',
    'AfterLLM 在时间与证据条件满足时引导改写。剩余时间需超过 18 秒，每轮最多使用一次改写机会。',
    'GROUNDED 是最终发布状态。核实语义审核是否通过，还要查同一快照、同一草稿对应的 ANSWER_VERIFY 记录。',
    '纠偏后的草稿一定会再执行一次 FINAL_VERIFY 吗？',
    '不会。当前 AgentHooks.finish 对仅引用附件的答案调用 verifyAnswer。有效知识库引用、非空答案且快照未变时，即使没有可复用的审核通过记录，仍可归为 GROUNDED。交接时依然检查运行 ID 和正文摘要。',
    {AgentHooks:'afterLlm、permitted 和 finish',JevRouter:'reviewDraftAnswer 与 verifyAnswer',JevDecisionPolicy:'误读、缺证与部分回答判定',ReviewAnchor:'核实定位词与原文片段',KeelAgentChat:'批准摘要与运行结果匹配'},
    ({box,link,label,table})=>{
      const review=box(56,217,328,146,'agent','ANSWER_VERIFY',['按需检查主张、引用与误读','语义核验单次至多 14 秒'],true);
      const research=box(497,163,389,107,'gate','NEEDS_RESEARCH','缺少事实且有预算时补查');
      const repair=box(497,319,389,107,'gate','NEEDS_REPAIR','识别误读，按核实过的原文纠偏');
      const again=box(997,217,387,146,'agent','经 assess 返回提示',['校验定位词、来源与引文','让 Keel 按提示继续推理']);
      link(review,research,'gate','r','l',[[438,290],[438,216.5]]);
      link(review,repair,'gate','r','l',[[438,290],[438,372.5]]);
      link(research,again,'agent','r','l',[[942,216.5],[942,290]]);
      link(repair,again,'agent','r','l',[[942,372.5],[942,290]]);
      label(56,475,'FinalizeAnswer    /    根据最终草稿重新判断');
      table(56,503,[420,439,469],['最终状态检查','当前处理','可观察结果'],[
        ['warn','快照变化、空稿或引用编号无效','阻止草稿发布','UNVERIFIED'],
        ['gate','没有库内引用，但明确引用附件','仅用对应附件做 FINAL_VERIFY','预算或核验不足时不发布草稿'],
        ['ink','无引用且没有引用附件','核对拒答、检索与缺证条件','按无据、证据不足或核验失败处理'],
        ['agent','有效库内引用，匹配草稿与快照记录','复用支持结论','GROUNDED 或 PARTIAL'],
        ['warn','有效库内引用，但无匹配通过记录','快照未变且答案非空，仍可发布','GROUNDED，未强制再做语义终审']
      ],54);
    });

  page(23,'both','怎样确认本轮没有依据',
    '检索为空和只命中背景材料要分别判断。模型说“没找到”不够，服务端还要检查查询、快照和核验记录。',
    '快照中任一向量片段的余弦距离 ≤ 0.35 会阻止弱证据转为无据。原始 BM25 分数不能直接用作概率。',
    '初始检索命中了合同的主体，但没有查到被问及的日期，智能推理能立即转通用回答吗？',
    '不能。已有线索时，除了首判和拒答审核条件，还须至少查三轮且连续两轮无新增，库内有答案概率不高于 0.10。附件、强命中、故障或缺少有效审核记录还会阻止进入通用分支。',
    {GroundingService:'快速回答的 emptyResult 和 reviewMiss',AgentHooks:'saveReview 与 uncitedState',EvidenceGap:'强命中与拒答检测',JevDecisionPolicy:'线索与审核判定',Policy:'两种模式的详细条件'},
    ({box,table,note})=>{
      box(56,180,617,102,'quick','快速回答  QUICK','由 GroundingService 检查检索诊断',true);
      box(768,180,616,102,'agent','智能推理  AGENT','由 AgentHooks 复核无引用草稿',true);
      table(56,329,[252,534,542],['无附件时的检查','快速回答','智能推理'],[
        ['ink','证据为空',['有实际查询，检索正常停止。未选择、未精读','任何证据，快照为空且未截断。'],['首判 EMPTY，至少查两轮，快照未截断。','当前快照和已选来源都为空，无检索或审核故障。']],
        ['gate','只有背景材料',['已允许兜底，质量为 PARTIAL，至少查两轮。','无精读、降级、未检查轮次、截断或强命中。'],['至少查两轮，首判 RESEARCH 或 EMPTY。','拒答核验通过，无可能支持项、截断或强命中。']],
        ['gate','弱证据的判定',['单独核对问题和证据。任何部分有支持的概率','≤ 0.10，只有背景的概率 ≥ 0.90。'],['无线索时有答案概率 ≤ 0.20。有线索时 ≤ 0.10，','还须至少查三轮且连续两轮没有进展。']],
      ],94);
      note(56,732,640,'warn','中止条件','取消、异常、核验失败或资料不充分，均不能直接授权兜底。');
      note(747,732,637,'agent','只有 NO_EVIDENCE 继续','即便确认无据，仍要检查全部选中库的授权，见第 24 页。');
    });

  page(24,'both','什么情况下可以使用通用知识',
    '快速回答与智能推理共用知识库策略。服务端先判定本轮证据状态，只有 NO_EVIDENCE 可以申请通用回答。',
    '默认 STRICT_ABSTAIN。通用生成只传规则与本轮问题，不附带检索材料、历史或工具，不写回 Keel 会话。',
    '两个库中只有一个允许通用回答，或者材料只支持问题的一部分，可以补上常识吗？',
    '都不可以。每个库都要可用、有可用检索方式且显式允许，当前轮次不能有附件。已有部分依据时返回有据部分或提示缺口。发布前再次检查策略，检测到伪造引用时丢弃通用答案。',
    {GroundingService:'allowsGeneral、emptyResult 和 reviewMiss',EvidenceGap:'强向量命中与拒答识别',AgentHooks:'uncitedState 的拒答条件',RagChatService:'finishWithoutEvidence 与独立生成',CitationMarkers:'解析引用编号',Policy:'强命中、弱证据和附件规则'},
    ({box,link,row,text,table,note})=>{
      table(56,169,[345,484,499],['本轮证据状态','处理方式','通用知识分支'],[
        ['agent','GROUNDED / PARTIAL','返回本轮接受的答案及对应依据','关闭，不能用常识填补未覆盖条件'],
        ['warn','UNVERIFIED','隐藏草稿，按条件提示或展示检索摘录','关闭，来源变化或核验失败不能授权'],
        ['gate','INSUFFICIENT','说明现有资料不足以确认答案','关闭，有资料但依据不足'],
        ['ink','NO_EVIDENCE','本轮符合无依据判定，继续检查策略','仅此状态可进入下方流程']
      ],58);
      const permit=box(56,531,375,126,'gate','允许生成吗？',['无附件、全部库就绪且可检索','各库均为 GENERAL_FALLBACK']);
      const make=box(532,531,376,126,'ink','独立生成',['调用默认回答模型','缓存全文，复查策略与引用']);
      const publish=box(1009,531,375,126,'agent','标明通用知识',['首行加声明，来源为空','在本地会话中保存'],true);
      row([permit,make,publish],'agent');
      text(482,564,'允许',20,'agent',true,'center',83);
      text(958,564,'通过',20,'agent',true,'center',83);
      const reject=box(56,745,852,81,'pale','未授权、授权失效或出现伪造引用时，返回无据提示');
      link(permit,reject,'warn','b',[187.5/852,0]);
      link(make,reject,'warn','b',[664/852,0]);
      note(1009,721,375,'gate','注意强命中',['向量余弦距离 ≤ 0.35 时，','不能把弱相关材料判成无据。']);
    });

  const esc=s=>String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
  const n=v=>Math.round(v*100)/100;
  function svg(pic) {
    const out=['<svg xmlns="http://www.w3.org/2000/svg" width="'+width+'" height="'+height+'" viewBox="0 0 '+width+' '+height+'" font-family="Arial, PingFang SC, Microsoft YaHei, sans-serif" stroke-linejoin="round" stroke-linecap="round">',
      '<title>'+esc(pic.title)+'</title><rect width="100%" height="100%" fill="#fff"/>'];
    for(const p of pic.parts) {
      const {type,x,y,w,h,fill,stroke,sw}=p;
      if(type==='text') {
        const [anchor,offset]={left:['start',0],center:['middle',.5],right:['end',1]}[p.align];
        out.push('<text x="'+n(x+w*offset)+'" y="'+n(y+h/2+p.size*.345)+'" font-size="'+p.size+'" font-weight="'+(p.bold?700:400)+'" fill="'+fill+'" text-anchor="'+anchor+'" xml:space="preserve">'+esc(p.value)+'</text>');
      } else if(type==='line') {
        let pts=p.points;
        if(p.arrow) {
          const [x,y]=pts.at(-1), [a,b]=pts.at(-2);
          const length=Math.hypot(x-a,y-b);
          const dx=(x-a)/length, dy=(y-b)/length;
          const point=(d,k)=>n(x-d*dx-k*dy)+','+n(y-d*dy+k*dx);
          out.push('<polygon fill="'+stroke+'" points="'+point(0,0)+' '+point(14,6.5)+' '+point(14,-6.5)+'"/>');
          pts=pts.slice(0,-1).concat([[n(x-dx*11),n(y-dy*11)]]);
        }
        out.push('<polyline points="'+pts.map(pt=>pt.join(',')).join(' ')+'" fill="none" stroke="'+stroke+'" stroke-width="'+sw+'"'+(p.dashed?' stroke-dasharray="8 7"':'')+'/>');
      } else {
        const geom=type==='rect'?'<rect x="'+x+'" y="'+y+'" width="'+w+'" height="'+h+'" rx="'+p.r+'"':'<ellipse cx="'+(x+w/2)+'" cy="'+(y+h/2)+'" rx="'+w/2+'" ry="'+h/2+'"';
        out.push(geom+' fill="'+fill+'" stroke="'+stroke+'" stroke-width="'+sw+'"/>');
      }
    }
    return out.join('\n')+'\n</svg>';
  }

  function drawio(revisions) {
    const out=['<?xml version="1.0" encoding="UTF-8"?>','<mxfile host="app.diagrams.net" compressed="false" pages="'+pages.length+'">'];
    const pt=([x,y],as)=>'<mxPoint x="'+n(x)+'" y="'+n(y)+'"'+(as?' as="'+as+'"':'')+'/>';
    function vertex(id,p,style,value='') {
      const {parent}=p;
      const x=n(p.x-(parent?.x||0)),y=n(p.y-(parent?.y||0));
      out.push('<mxCell id="'+id+'" value="'+esc(value)+'" style="'+style+'" parent="'+(parent?.id||'1')+'" vertex="1"><mxGeometry x="'+x+'" y="'+y+'" width="'+n(p.w)+'" height="'+n(p.h)+'" as="geometry"/></mxCell>');
    }
    for(const pic of pages) {
      out.push('<diagram id="documind-'+pic.id+'" name="'+esc(pic.title)+'" data-source="'+revisions.get(pic.id)+'"><mxGraphModel grid="0" page="1" pageScale="1" pageWidth="'+width+'" pageHeight="'+height+'" background="#ffffff"><root><mxCell id="0"/><mxCell id="1" parent="0"/>');
      const groups=new Set();
      pic.parts.forEach((p,i)=>{
        const id='v'+i;
        if(p.parent && !groups.has(p.parent.id)){
          vertex(p.parent.id,p.parent,'group;');
          groups.add(p.parent.id);
        }
        if(p.type==='text') {
          vertex(id,p,'text;html=0;align='+p.align+';verticalAlign=middle;spacing=0;whiteSpace=nowrap;strokeColor=none;fillColor=none;fontFamily=Arial;fontSize='+p.size+';fontStyle='+(p.bold?1:0)+';fontColor='+p.fill+';',p.value);
        } else if(p.type==='line'){
          const points=p.points;
          const terminals=p.from?' source="'+p.from+'" target="'+p.to+'"':'';
          const ends=p.from?'exitX='+p.start[0]+';exitY='+p.start[1]+';exitPerimeter=0;entryX='+p.end[0]+';entryY='+p.end[1]+';entryPerimeter=0;':'';
          const style='edgeStyle=none;rounded=0;endArrow='+(p.arrow?'block':'none')+';endSize=10;strokeWidth='+p.sw+';strokeColor='+p.stroke+';'+(p.dashed?'dashed=1;dashPattern=4 3;':'')+ends;
          const mid=points.length>2?'<Array as="points">'+points.slice(1,-1).map(v=>pt(v)).join('')+'</Array>':'';
          out.push('<mxCell id="'+id+'" edge="1" parent="1"'+terminals+' style="'+style+'"><mxGeometry relative="1" as="geometry">'+pt(points[0],'sourcePoint')+pt(points.at(-1),'targetPoint')+mid+'</mxGeometry></mxCell>');
        } else {
          const shape=p.type==='ellipse'?'ellipse;':p.r?'rounded=1;absoluteArcSize=1;arcSize='+p.r*2+';':'rounded=0;';
          vertex(id,p,shape+'strokeWidth='+p.sw+';fillColor='+p.fill+';strokeColor='+p.stroke+';');
        }
      });
      out.push('</root></mxGraphModel></diagram>');
    }
    return out.join('\n')+'\n</mxfile>\n';
  }
  return {pages,svg,drawio};
})();

// 两种格式共用以上定义，导出与校验均无需联网或启动 DocuMind。
if (typeof window==='undefined' && typeof require==='function') {
  const fs=require('node:fs'), path=require('node:path');
  const target=path.join(__dirname,'DocuMind-RAG.drawio');
  const args=process.argv.slice(2);
  if (args.length!==1 || !['--write','--check'].includes(args[0])) {
    throw Error('用法  node docs/diagrams/atlas.js --write | --check');
  }
  // 每页只跟踪它实际链接的文件。代码变化提示人工复核，不声称自动证明图意。
  const {createHash}=require('node:crypto');
  const links=new Map(), revisions=new Map();
  for(const [i,p] of Atlas.pages.entries()){
    if(p.id!=='p'+String(i+1).padStart(2,'0'))throw Error(p.id+' 页码不连续');
    if(!p.tip || !p.q || !p.a || !p.code.length)throw Error(p.id+' 缺少读图提示、自测或源码');
    const revision=createHash('sha256');
    for(const ref of p.code) {
      const source=path.resolve(__dirname,'../..',ref.path);
      if(!fs.existsSync(source))throw Error(p.title+' 链接失效 '+ref.path);
      if(!links.has(ref.path))links.set(ref.path,fs.readFileSync(source,'utf8').replace(/\r\n/g,'\n'));
      revision.update(ref.path).update('\0').update(links.get(ref.path)).update('\0');
    }
    revisions.set(p.id,revision.digest('hex').slice(0,20));
    for(const v of p.parts){
      const bounds=v.points||[[v.x,v.y],[v.x+v.w,v.y+v.h]];
      if(bounds.some(([x,y])=>!(x>=0 && x<=p.width && y>=0 && y<=p.height)))throw Error(p.id+' 图元越界 '+JSON.stringify(v));
    }
    if(/NaN|undefined/.test(Atlas.svg(p)))throw Error(p.id+' 图元异常');
  }
  const file=Atlas.drawio(revisions);
  if(args[0]==='--write')fs.writeFileSync(target,file);
  else {
    const previous=fs.readFileSync(target,'utf8');
    const changed=Atlas.pages.filter(p=>!previous.includes('id="documind-'+p.id+'" name="'+p.title+'" data-source="'+revisions.get(p.id)+'"'));
    if (changed.length)throw Error('关联文件有变化，请先复核这些图页  '+changed.map(p=>p.title).join('、'));
    if(previous!==file)throw Error('源图和浏览页不一致，请核对手动修改后再执行 --write');
  }
  console.log(Atlas.pages.length+' 页图解，'+links.size+' 个源文件与文档，draw.io 和浏览页定义一致');
}
