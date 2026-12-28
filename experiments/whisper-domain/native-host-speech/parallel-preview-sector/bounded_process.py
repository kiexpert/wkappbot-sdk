"""Linux research runner process isolation: never leave an owned subprocess group alive.
No daemonization or new sessions are allowed in children of this helper; used only for pinned tools.
"""
import ctypes,os,pathlib,signal,subprocess,sys,tempfile,time

# Adopt orphaned grandchildren of our tools after group termination, then reap only
# this tool's process group. Dedicated single-runner process, no unrelated children touched.
def enable_subreaper():
    if sys.platform!='linux':raise RuntimeError('Linux process-group proof required')
    libc=ctypes.CDLL(None,use_errno=True)
    if libc.prctl(36,1,0,0,0)!=0:raise OSError(ctypes.get_errno(),'subreaper setup failed')

def group_alive(pgid):
    try:os.killpg(pgid,0);return True
    except ProcessLookupError:return False

def signal_group(pgid,sig):
    try:os.killpg(pgid,sig)
    except ProcessLookupError:pass

def reap_group(pgid):
    while True:
        try:
            pid,_=os.waitpid(-pgid,os.WNOHANG)
            if pid==0:return
        except ChildProcessError:return

def terminate(p,grace=1.0):
    """TERM then KILL the entire owned group, drain bounded, reap descendants."""
    pgid=p.pid;signal_group(pgid,signal.SIGTERM)
    until=time.monotonic()+grace
    while time.monotonic()<until:
        p.poll()
        if p.returncode is not None:reap_group(pgid)
        if not group_alive(pgid):break
        time.sleep(.02)
    if group_alive(pgid):signal_group(pgid,signal.SIGKILL)
    # No later unbounded communicate: if a child escaped the session, close pipes
    # and fail; the helper makes no claim about deliberately detached processes.
    try:p.communicate(timeout=2)
    except subprocess.TimeoutExpired:
        for f in (p.stdin,p.stdout,p.stderr):
            if f is not None:f.close()
        p.wait(timeout=2)
    until=time.monotonic()+2
    while time.monotonic()<until:
        reap_group(pgid)
        if not group_alive(pgid):return
        signal_group(pgid,signal.SIGKILL);time.sleep(.02)
    raise RuntimeError('owned subprocess group cleanup incomplete')

def run_bounded(cmd,*,timeout,input=None,capture_output=False,check=False,grace=1.0):
    if not isinstance(timeout,(int,float)) or not 0<timeout<=900:raise ValueError('bounded timeout required')
    enable_subreaper()
    safe_name=pathlib.Path(cmd[0]).name
    p=subprocess.Popen(cmd,start_new_session=True,stdin=subprocess.PIPE if input is not None else subprocess.DEVNULL,
        stdout=subprocess.PIPE if capture_output else None,stderr=subprocess.PIPE if capture_output else None)
    try:stdout,stderr=p.communicate(input=input,timeout=timeout)
    except subprocess.TimeoutExpired:
        terminate(p,grace);raise subprocess.TimeoutExpired([safe_name],timeout) from None
    except BaseException:
        terminate(p,grace);raise
    # Normal direct parent can exit while descendants survive with closed pipes.
    # Do not treat that as success or leak its group.
    reap_group(p.pid)
    if group_alive(p.pid):
        terminate(p,grace);raise RuntimeError('tool exited with live descendants')
    result=subprocess.CompletedProcess([safe_name],p.returncode,stdout,stderr)
    if check and result.returncode:raise subprocess.CalledProcessError(result.returncode,[safe_name])
    return result

def self_test():
    assert run_bounded([sys.executable,'-c','print("ready")'],timeout=2,capture_output=True,check=True).stdout==b'ready\n'
    # GNU time when present, otherwise a small waiting wrapper models its parent role.
    # GNU time itself is absent in this dry-test VM; the actual runner still requires it.
    with tempfile.TemporaryDirectory(prefix='wk-group-proof-') as temp:
        marker=pathlib.Path(temp)/'pids';rss=pathlib.Path(temp)/'rss'
        code='''import os,pathlib,signal,sys,time
signal.signal(signal.SIGTERM,signal.SIG_IGN)
child=os.fork()
if child==0:
 signal.signal(signal.SIGTERM,signal.SIG_IGN)
 while True: time.sleep(.1)
pathlib.Path(sys.argv[1]).write_text(f"{os.getpid()} {child} {os.getpgrp()}")
while True: time.sleep(.1)
'''
        start=time.monotonic()
        child_cmd=[sys.executable,'-c',code,str(marker)]
        wrapper=['/usr/bin/time','-f','%M','-o',str(rss)] if pathlib.Path('/usr/bin/time').is_file() else [sys.executable,'-c','import subprocess,sys; sys.exit(subprocess.call(sys.argv[1:]))']
        try:run_bounded(wrapper+child_cmd,timeout=.7,capture_output=True,grace=.2)
        except subprocess.TimeoutExpired:pass
        else:raise AssertionError('stubborn group did not time out')
        assert marker.exists(),'test did not start child'
        parent,child,group=map(int,marker.read_text().split())
        assert not group_alive(group) and not pathlib.Path(f'/proc/{parent}').exists() and not pathlib.Path(f'/proc/{child}').exists(),'leaked process'
        assert time.monotonic()-start<5
    print('PASS normal command and stubborn timed parent/grandchild: TERM/KILL, group gone, both descendants reaped')
if __name__=='__main__':self_test()
