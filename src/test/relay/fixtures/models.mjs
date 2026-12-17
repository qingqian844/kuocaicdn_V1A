// Synthetic directory, used only by the offline preview and integration tests.
// None of these model records, prices or endorsements enter a site installation.
import {change} from '../../../main/resources/kuocai-relay-worker/app/management.mjs'
import {actors,makeModel,makeChannel} from './relay.mjs'
export function seedProfiles(db){
  const write=p=>change(db,actors.admin,p)
  const profile=(name,props)=>{
    const {updated}=db.get('SELECT updated FROM models WHERE name=?',name)
    write({action:'model.profile',name,updated,profile:props})
  }
  const text={vendor:'括彩实验室',language:'中文、英文',family:'云帆',capabilities:['system','tools','json']}
  profile('kc-chat',{...text,title:'云帆 Flash',version:'2.0',context:131072,maxInput:122880,
    summary:'轻量对话模型，适合高频客服咨询、工单分类和结构化信息提取。',
    description:'将用户的问题整理成工单摘要，提取域名、时间和影响范围，便于交给运维同事复核。答复可以逐段返回，也可以要求固定格式。\n支持两种对话接口。首次联调建议从短提示词开始，再接入自己的工具。',
    recommendations:{support:'适合高频咨询，可从用户描述中提取域名、故障时间和工单分类。',document:'适合提炼文档中的操作步骤，生成统一格式的要点清单。',writing:'快速起草短通知、活动文案和工单回复。'}})
  write(makeModel('kc-chat-v1','chat',{inputRate:'1.20',outputRate:'4.80',maxOutput:2048}))
  profile('kc-chat-v1',{...text,title:'云帆 Lite',version:'1.0',context:32768,maxInput:30720,capabilities:['system'],
    summary:'面向短文本的轻量版本，适合常见问题解答、标签整理和句子改写。',
    recommendations:{support:'输入、输出单价较低，适合简短的常见问题和标准答复。',writing:'适合润色一句话提示、改写标题和生成多个文案草稿。'}})
  write(makeModel('kc-reason','chat',{inputRate:'5.60',outputRate:'18.00',maxOutput:16384}))
  profile('kc-reason',{vendor:'北辰智能',title:'北辰 Pro',version:'3.2',context:262144,maxInput:245760,language:'中文、英文、日文',
    summary:'结合图文理解与推理，适合技术文档问答、报错分析和多步骤问题。',
    capabilities:['vision','thinking','tools','parallel','json','system'],
    description:'适合把复杂任务拆成若干步骤，整理不同方案的限制。图文模式用于分析图表和截图，调用时请遵循上游支持的格式。',
    recommendations:{develop:'适合阅读较长代码片段、解释错误和设计单元测试。',reasoning:'可梳理多步条件，对比不同缓存策略的取舍。',vision:'可结合图表和文字描述，辅助理解流量变化。',document:'上下文窗口较大，适合对照多篇运维手册。'}})
  write(makeChannel('main',{'kc-chat-v1':'demo-chat-v1','kc-reason':'demo-reason'},{label:'模型广场演示线路'}))
  profile('kc-claude',{vendor:'星河智算',title:'星河 Messages',context:196608,maxInput:180224,version:'1.6',language:'中文、英文',
    summary:'兼容 Messages 协议，适合阅读长文、整理多轮会话和接入已有应用。',capabilities:['vision','tools','system'],
    recommendations:{support:'适合梳理多轮沟通记录，生成有上下文的交接摘要。',document:'擅长长文整理，可按章节输出重点与待办事项。',develop:'可按已有 Messages 格式接入编程助手。',vision:'通过消息接口为图片生成说明。',writing:'适合起草长文、帮助文档和服务公告。'}})
  profile('kc-vector',{vendor:'括彩实验室',title:'云帆 Embedding',maxInput:8192,language:'中文、英文',capabilities:['dimensions'],
    summary:'将工单和知识库文章转为向量，适合查找相似问题和关联文档。',
    recommendations:{retrieval:'只按输入计价，适合批量制作帮助中心文章的检索索引。'}})
  profile('kc-image',{vendor:'晴空创意',title:'晴空画布',capabilities:['batch','size'],
    summary:'同步返回图片结果，可选择常用画幅和生成数量。',
    recommendations:{art:'适合快速预览海报、文章封面和活动插图。'}})
  profile('kc-draw',{vendor:'晴空创意',title:'晴空绘图',summary:'在后台排队绘图，任务完成后可继续放大、生成变体或重新绘制。',
    recommendations:{art:'适合长时间创作，可离开页面并在绘图任务中查看结果。'}})
}
