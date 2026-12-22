#!/usr/bin/env python3
"""Prepare persistent RocketMQ volumes without stopping or replacing the operator's broker."""
import argparse,json,os,subprocess,sys,tempfile,tarfile
from pathlib import Path
HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]

def run(args,**kwargs): return subprocess.run(args,check=True,**kwargs)
def inspect(name,field):
    result=subprocess.run(['docker','inspect',name,'--format',field],capture_output=True,text=True)
    return result.stdout.strip() if result.returncode==0 else None

def broker_image(broker):
    image = inspect(broker, '{{.Image}}')
    if image:
        return image
    compose = HERE / 'docker-compose.yml'
    config = subprocess.check_output(
        ['docker', 'compose', '-f', str(compose), 'config', '--format', 'json'], text=True
    )
    return json.loads(config)['services']['broker']['image']


def main():
    os.umask(0o077)
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--broker',default='documind-rmq-broker')
    parser.add_argument('--store-volume',default='documind-rocketmq-store')
    parser.add_argument('--logs-volume',default='documind-rocketmq-logs')
    args=parser.parse_args()
    running=inspect(args.broker,'{{.State.Running}}')
    if running=='true': raise RuntimeError('Stop the backend and broker first; this tool never stops them')
    image = broker_image(args.broker)
    uid=subprocess.check_output(['docker','run','--rm','--network','none','--entrypoint','id',image,'-u'],text=True).strip()
    gid=subprocess.check_output(['docker','run','--rm','--network','none','--entrypoint','id',image,'-g'],text=True).strip()
    for volume in [args.store_volume,args.logs_volume]:
        found=subprocess.run(['docker','volume','inspect',volume],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        if found.returncode==0: raise RuntimeError('Target volume already exists; inspect it instead of overwriting: '+volume)
    (ROOT/'.tmp').mkdir(exist_ok=True,mode=0o700)
    with tempfile.TemporaryDirectory(prefix='mq-storage-',dir=ROOT/'.tmp') as work:
        work=Path(work)
        for name,volume in [('store',args.store_volume),('logs',args.logs_volume)]:
            folder=work/name;folder.mkdir()
            if running is not None:
                run(['docker','cp',args.broker+':/home/rocketmq/'+name+'/.',str(folder)],stdout=subprocess.DEVNULL)
            archive=work/(name+'.tar')
            with tarfile.open(archive,'w') as output: output.add(folder,arcname='.')
            run(['docker','volume','create',volume],stdout=subprocess.DEVNULL)
            with archive.open('rb') as source:
                run(['docker','run','--rm','-i','--network','none','--user','0','--mount','type=volume,src='+volume+',dst=/restore','--entrypoint','sh',image,'-c','tar -C /restore -xf - && chown -R '+uid+':'+gid+' /restore'],stdin=source)
    print('Prepared persistent broker store/log volumes. Source container was not removed. Start the updated compose file when ready.')

if __name__=='__main__':
    try: main()
    except Exception as error: print('MQ storage preparation stopped:',str(error),file=sys.stderr);sys.exit(1)
