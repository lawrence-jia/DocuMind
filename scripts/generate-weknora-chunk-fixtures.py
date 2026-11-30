#!/usr/bin/env python3
"""Generate Java parity fixtures from a pinned local Go chunker. Go is only a development oracle."""
import argparse,hashlib,json,pathlib,random,shutil,subprocess,tempfile
p=argparse.ArgumentParser();p.add_argument('weknora',type=pathlib.Path);p.add_argument('--output',type=pathlib.Path,default=pathlib.Path('backend/documind-L1-doc/src/test/resources/chunking/weknora-parity.json'));a=p.parse_args()
commit=subprocess.check_output(['git','-C',str(a.weknora),'rev-parse','HEAD'],text=True).strip()
source=a.weknora/'internal/infrastructure/chunker'
cases=[]
def add(name,text,**kw):
 d=dict(name=name,text=text,strategy='auto',chunkSize=512,overlapSize=80,tokenLimit=0,enableParentChild=False,parentChunkSize=4096,childChunkSize=384,separators=['\n\n','\n','。'],languages=[]);d.update(kw);cases.append(d)
add('empty','');add('blank','\n\n \t\n');add('long-unseparated','x'*2000,strategy='recursive');add('hard-ceiling','x'*16000,strategy='recursive');add('large-heading-window','# One\n'+'text. '*1600+'\n# Two\n'+'more. '*1600,chunkSize=12000,overlapSize=800)
for lang in ['zh','en','de','mixed']:
 for parent in [False,True]:add('token-'+lang+'-'+str(parent),'# Root\n## A\n'+('中文😀 text is here.\n'*35)+'## B\n'+('more。text\n'*20)+'## C\nend.',chunkSize=100,overlapSize=80,tokenLimit=20,languages=[lang],enableParentChild=parent,parentChunkSize=300,childChunkSize=90)
for i,text in enumerate(['intro\n\nalpha. beta\ngamma。delta\nend','first https://example.com/path word tail. next text\nmore content。suffix','abc\r\n\r\ndef。ghi. jkl\nend','left $$a. b\n c$$\nright。useful text','left [a](https://x.y/a)\nnext。tail text','left `code. value`\nnext。tail text']):add('overlap-'+str(i),(text+'\n')*8,strategy='recursive',chunkSize=100,overlapSize=49)
for i,table in enumerate(['| A | B |\n| --- | --- |\n'+'| 苹果😀 | 12345 |\n'*25,'||\n| --- | --- |\n| Name | Amount |\n'+'| value | 10 |\n'*25,'| A | B |\n| --- | --- |\n'+'| value | 10 |\n'*8+'\n| X | Y | Z |\n| --- | --- | --- |\n'+'| a | b | c |\n'*8,'| A | B |\n| --- | --- |\n'+'| escaped \\| pipe | 10 |\n'*15]):
 for mode in ['recursive','heading','auto']:
  for parent in [False,True]:add('table-%s-%s-%s'%(i,mode,parent),'# Root\n\n## Part\n'+table+'\n## End\nend',strategy=mode,chunkSize=120,overlapSize=20,enableParentChild=parent,parentChunkSize=300,childChunkSize=100)
for i,text in enumerate(['~~~md\n# fake\n## fake\n### fake\n~~~\n# real\nend','```\n# unclosed\n## fake\nend','<img src="some image path" />\n'+'body '*50,'<table><tr><td>long content. '+('cell '*80)+'</td></tr></table>','`inline` text\n# A\n# B\n# C\n','    ```\n# indented\n```\n# end\n','## C#\ntext\n## F#\ntext\n## code ###\nend']):add('syntax-'+str(i),text,chunkSize=100,overlapSize=30)
for lang in [[],['en'],['de'],['zh'],['mixed']]:add('chapters-'+str(lang),'Chapter 1 Intro\n'+'English line.\n'*15+'Kapitel 2 Ziel\n'+'Text ist mit und das.\n'*15+'第三章 后续\n'+'中文文字。\n'*30,strategy='heuristic',languages=lang,chunkSize=140,overlapSize=50)
add('empty-strategy-legacy','# A\na\n# B\nb\n# C\nc',strategy='');add('excess-overlap','Paragraph one.\n\n'*50,chunkSize=100,overlapSize=100);add('terminal-line-profile','# A\n# B\n# C\n'+('\n'*597),chunkSize=100,overlapSize=10)
add('exact-hard-ceiling-with-spaces',('word '*2995)+'x'*25,strategy='recursive')
add('protected-exact-hard-ceiling','```\n'+('word '*2990)+'x'*40+'\n```',strategy='recursive')
add('huge-token-budget-heading','# One\n'+'x'*10000+'\n# Two\n'+'y'*10000,strategy='heading',chunkSize=16000,overlapSize=80,tokenLimit=10000)
add('empty-separators','foo\n'*500,separators=[])
add('unicode-whitespace','\u00a0\u0085intro\n\n'+('Text。\n'*100)+'\u3000')
r=random.Random(3342);pieces=['中文😀 text。','\n\n','\u2028','\f','## Heading\n','`inline code`','$$x^2+y^2=z^2$$','![plot](resource://AAAAAAAAAAAAAAAAAAAAAA)','English sentence.\n','| A | B |\n| --- | --- |\n| one | two |\n']
for i in range(70):add('mixed-%03d'%i,''.join(r.choice(pieces) for _ in range(30)),strategy=['auto','recursive','heading','heuristic'][i%4],chunkSize=[100,200,512][i%3],overlapSize=[0,20,80][i%3],enableParentChild=i%2==0,parentChunkSize=500,childChunkSize=100,tokenLimit=30 if i%3==0 else 0,languages=[['zh'],['en'],[]][i%3])
with tempfile.TemporaryDirectory(prefix='weknora-chunk-oracle-') as directory:
 root=pathlib.Path(directory);(root/'chunker').mkdir();(root/'logger').mkdir();(root/'docparser').mkdir();hashes={}
 for file in source.glob('*.go'):
  if file.name.endswith('_test.go'):continue
  raw=file.read_text();hashes[file.name]=hashlib.sha256(file.read_bytes()).hexdigest();(root/'chunker'/file.name).write_text(raw.replace('github.com/Tencent/WeKnora/internal/logger','oracle/logger').replace('github.com/Tencent/WeKnora/internal/infrastructure/docparser','oracle/docparser'))
 (root/'go.mod').write_text('module oracle\ngo 1.26.0\n')
 (root/'logger/log.go').write_text('package logger\nimport "context"\nfunc Debugf(_ context.Context,_ string,_ ...any) {}\n')
 (root/'docparser/stub.go').write_text('package docparser\nfunc UnwrapLinkedImages(s string)string{panic("not part of chunk splitting oracle")}\n')
 (root/'main.go').write_text('''package main
import("encoding/json";"os";"bufio";"oracle/chunker")
type Input struct{Name,Text,Strategy string; ChunkSize,OverlapSize,TokenLimit,ParentChunkSize,ChildChunkSize int;EnableParentChild bool;Separators,Languages []string}
func emit(encoder *json.Encoder,data map[string]any){raw,err:=json.Marshal(data);if err!=nil{panic(err)};var wire map[string]any;json.Unmarshal(raw,&wire);for _,key:=range []string{"parents","children"}{rows,_:=wire[key].([]any);for _,item:=range rows{row:=item.(map[string]any);chunk:=chunker.Chunk{Content:row["Content"].(string),ContextHeader:row["ContextHeader"].(string)};row["EmbeddingContent"]=chunk.EmbeddingContent()}};encoder.Encode(wire)}
func main(){scanner:=bufio.NewScanner(os.Stdin);scanner.Buffer(make([]byte,4096),16000000);encoder:=json.NewEncoder(os.Stdout);for scanner.Scan(){var in Input;if err:=json.Unmarshal(scanner.Bytes(),&in);err!=nil{panic(err)};cfg:=chunker.SplitterConfig{ChunkSize:in.ChunkSize,ChunkOverlap:in.OverlapSize,Strategy:in.Strategy,TokenLimit:in.TokenLimit,Languages:in.Languages,Separators:in.Separators};if in.EnableParentChild{base:=chunker.NormalizeSplitterConfig(cfg);p,c:=chunker.DeriveParentChildConfigs(base,in.ParentChunkSize,in.ChildChunkSize);out,diag:=chunker.SplitParentChildWithDiagnostics(in.Text,p,c);emit(encoder,map[string]any{"parents":out.Parents,"children":out.Children,"diagnostics":diag})}else{out,diag:=chunker.SplitWithDiagnostics(in.Text,cfg);emit(encoder,map[string]any{"parents":[]chunker.Chunk{},"children":out,"diagnostics":diag})}}}
''')
 result=subprocess.run(['go','run','.'],cwd=root,input=''.join(json.dumps(c,ensure_ascii=False)+'\n' for c in cases),text=True,capture_output=True,check=True)
 outputs=[json.loads(line) for line in result.stdout.strip("\n").split("\n")]
assert len(outputs)==len(cases)
a.output.parent.mkdir(parents=True,exist_ok=True);a.output.write_text(json.dumps({'referenceCommit':commit,'sourceSha256':hashes,'cases':[{'input':c,'expected':v} for c,v in zip(cases,outputs)]},ensure_ascii=False,indent=2)+'\n');print(f'{len(cases)} cases -> {a.output}')
