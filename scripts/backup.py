#!/usr/bin/env python3
"""Local Docker backup/restore. Online: PostgreSQL only. Full: stopped backend + stopped RustFS volume."""
import argparse
import datetime as dt
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import socket
import subprocess
import sys
import uuid

ROOT=Path(__file__).resolve().parent.parent
MARKER="documind-backup-v1"

def run(command,**kwargs):
    result=subprocess.run(command,check=False,**kwargs)
    if result.returncode: raise RuntimeError("Command failed: "+Path(command[0]).name)
    return result

def config(path):
    values=json.loads(Path(path).read_text())
    values["docker_bin"]=shutil.which(os.environ.get("DOCKER_BIN") or values.get("docker_bin","docker")) or values.get("docker_bin","docker")
    output=Path(values.get("output_dir",".backups"))
    values["output_dir"]=str(output if output.is_absolute() else ROOT/output)
    for key in ("database","database_user"):
        if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]{0,62}",values[key]): raise ValueError("Invalid database identifier")
    if int(values.get("retention_days",14))<1: raise ValueError("retention_days must be positive")
    return values

def docker(c,*args): return [c["docker_bin"],*args]

def inspect(c,name,field):
    result=subprocess.run(docker(c,"inspect",name,"--format",field),text=True,capture_output=True)
    return result.stdout.strip() if result.returncode==0 else None

def require_stopped(c):
    name=c.get("backend_container","documind-backend")
    if inspect(c,name,"{{.State.Running}}") == "true": raise RuntimeError("Stop the backend before full backup or replacement restore")
    with socket.socket() as connection:
        connection.settimeout(1)
        if connection.connect_ex((c.get("backend_host","localhost"),int(c.get("backend_port",9090))))==0:
            raise RuntimeError("Backend port is still accepting connections; stop it first")

def write_json(path,value):
    with path.open("x",encoding="utf-8") as output: json.dump(value,output,ensure_ascii=False,indent=2);output.write("\n")

def prune(c):
    cutoff=dt.datetime.now(dt.timezone.utc)-dt.timedelta(days=int(c.get("retention_days",14)))
    for directory in Path(c["output_dir"]).glob("documind-*"):
        manifest=directory/"manifest.json"
        if not manifest.is_file(): continue
        try: value=json.loads(manifest.read_text())
        except (ValueError,OSError): continue
        if value.get("generator")!=MARKER or value.get("status") not in ("complete","failed"): continue
        if dt.datetime.fromisoformat(value["created_at"])<cutoff: shutil.rmtree(directory)

def backup(c,full):
    if full:
        require_stopped(c)
        if inspect(c,c["rustfs_container"],"{{.State.Running}}")!="false":
            raise RuntimeError("Full volume backup requires the operator to stop RustFS; this tool never stops it")
    root=Path(c["output_dir"]);root.mkdir(parents=True,exist_ok=True,mode=0o700)
    stamp=dt.datetime.now(dt.timezone.utc)
    directory=root/("documind-"+stamp.strftime("%Y%m%dT%H%M%SZ")+"-"+uuid.uuid4().hex[:8]);directory.mkdir(mode=0o700)
    manifest={"generator":MARKER,"status":"running","created_at":stamp.isoformat(),"database":c["database"],"scope":"database-and-rustfs" if full else "database-only","schema":"public"}
    try:
        dump=directory/"database.backup"
        with dump.open("xb") as output:
            run(docker(c,"exec",c["postgres_container"],"pg_dump","-U",c["database_user"],"-d",c["database"],"-Fc"),stdout=output,stderr=subprocess.PIPE)
        with dump.open("rb") as source:
            run(docker(c,"exec","-i",c["postgres_container"],"pg_restore","--list"),stdin=source,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
        if full:
            image=inspect(c,c["rustfs_container"],"{{.Image}}")
            if not image: raise RuntimeError("RustFS container image was not found")
            manifest["rustfs_image"]=image
            with (directory/"rustfs-data.tar").open("xb") as output:
                run(docker(c,"run","--rm","--network","none","--read-only","--volumes-from",c["rustfs_container"]+":ro","--entrypoint","tar",image,"-C","/data","-cf","-","."),stdout=output,stderr=subprocess.PIPE)
        manifest["status"]="complete";write_json(directory/"manifest.json",manifest)
        try: prune(c)
        except OSError: print("Backup completed; old backup cleanup failed",file=sys.stderr)
        print("Backup complete:",directory)
        print("Scope:",manifest["scope"])
    except Exception:
        manifest["status"]="failed"
        if not (directory/"manifest.json").exists(): write_json(directory/"manifest.json",manifest)
        raise
    return directory

def restore(c,directory,target,objects_volume,replace,confirm):
    if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]{0,62}",target): raise ValueError("Invalid target database")
    directory=Path(directory);manifest=json.loads((directory/"manifest.json").read_text())
    if manifest.get("generator")!=MARKER or manifest.get("status")!="complete": raise ValueError("Not a complete DocuMind backup")
    with (directory/"database.backup").open("rb") as source:
        run(docker(c,"exec","-i",c["postgres_container"],"pg_restore","--list"),stdin=source,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
    if objects_volume:
        if manifest["scope"]!="database-and-rustfs" or not (directory/"rustfs-data.tar").is_file(): raise ValueError("This backup contains no object volume")
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,100}",objects_volume): raise ValueError("Invalid volume name")
        if not re.fullmatch(r"sha256:[a-f0-9]{64}",manifest.get("rustfs_image","")): raise ValueError("Invalid recorded image identifier")
        run(docker(c,"image","inspect",manifest["rustfs_image"]),stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
        present=subprocess.run(docker(c,"volume","inspect",objects_volume),stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        if present.returncode==0: raise ValueError("Objects target volume must be new and empty")
    if replace:
        if confirm!=target: raise ValueError("Replacement requires --confirm-target matching --target-db")
        require_stopped(c)
        if target==c["database"] and not objects_volume and manifest["scope"]=="database-and-rustfs":
            raise ValueError("A full replacement also requires an explicit objects target volume")
        run(docker(c,"exec",c["postgres_container"],"dropdb","-U",c["database_user"],target),stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
    elif target==c["database"]:
        raise ValueError("Default restore cannot overwrite the configured business database")
    # createdb fails if the target already exists; it is never silently reused.
    run(docker(c,"exec",c["postgres_container"],"createdb","-U",c["database_user"],target),stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
    with (directory/"database.backup").open("rb") as source:
        run(docker(c,"exec","-i",c["postgres_container"],"pg_restore","-U",c["database_user"],"-d",target,"--no-owner","--no-privileges","--exit-on-error"),stdin=source,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
    check=run(docker(c,"exec",c["postgres_container"],"psql","-X","-U",c["database_user"],"-d",target,"-Atc","SELECT count(*) FROM information_schema.tables WHERE table_schema='public'"),capture_output=True,text=True)
    if int(check.stdout.strip())<24: raise RuntimeError("Restored schema is incomplete; target was preserved for inspection")
    if objects_volume:
        run(docker(c,"volume","create",objects_volume),stdout=subprocess.DEVNULL)
        with (directory/"rustfs-data.tar").open("rb") as source:
            run(docker(c,"run","--rm","-i","--network","none","--read-only","--mount","type=volume,src="+objects_volume+",dst=/data","--entrypoint","tar",manifest["rustfs_image"],"-C","/data","-xf","-"),stdin=source,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
    print("Restore completed into isolated target:",target)
    if objects_volume: print("Restored objects volume:",objects_volume)
    print("Verify the restored instance before switching application connections; use a fresh Redis database for its sessions/cache.")

def schedule(c,path,install):
    python=str(Path(sys.executable).resolve());script=str(Path(__file__).resolve());cfg=str(Path(path).resolve())
    out=Path(c["output_dir"]);out.mkdir(parents=True,exist_ok=True,mode=0o700)
    log=out/"scheduled-backup.log";log.touch(mode=0o600,exist_ok=True)
    tag="# documind-db-backup"
    command=" ".join(shlex.quote(value) for value in (python,"-I",script,"--config",cfg,"backup"))
    line="23 3 * * * DOCKER_BIN="+shlex.quote(c["docker_bin"])+" "+command+" >> "+shlex.quote(str(log))+" 2>&1 "+tag
    if not install: print(line);return
    current=subprocess.run(["crontab","-l"],capture_output=True,text=True)
    previous=current.stdout if current.returncode==0 else ""
    updated="\n".join(row for row in previous.splitlines() if tag not in row)+"\n"+line+"\n"
    run(["crontab","-"],input=updated,text=True);print("Installed user backup schedule: daily at 03:23 (host local time)")

def main():
    os.umask(0o077)
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config",default=str(ROOT/"docker/backup/config.example.json"))
    commands=parser.add_subparsers(dest="command",required=True)
    create=commands.add_parser("backup");create.add_argument("--full",action="store_true")
    recover=commands.add_parser("restore");recover.add_argument("directory");recover.add_argument("--target-db",required=True);recover.add_argument("--objects-volume");recover.add_argument("--replace-existing",action="store_true");recover.add_argument("--confirm-target")
    timing=commands.add_parser("schedule");timing.add_argument("--install",action="store_true")
    args=parser.parse_args();c=config(args.config)
    if args.command=="backup": backup(c,args.full)
    elif args.command=="restore": restore(c,args.directory,args.target_db,args.objects_volume,args.replace_existing,args.confirm_target)
    else: schedule(c,args.config,args.install)

if __name__=="__main__":
    try: main()
    except Exception as error: print("Backup operation failed:",str(error),file=sys.stderr);sys.exit(1)
