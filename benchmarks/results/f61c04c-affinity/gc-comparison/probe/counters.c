#define _GNU_SOURCE
#include <jni.h>
#include <linux/perf_event.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <sched.h>
#include <errno.h>
#include <string.h>
#include <stdio.h>
#include <stdint.h>
#include <time.h>
static _Thread_local int leader = -1, follower = -1;
static void fail(JNIEnv *e, const char *step) {
    char msg[256];
    snprintf(msg, sizeof msg, "%s: %s", step, strerror(errno));
    (*e)->ThrowNew(e, (*e)->FindClass(e, "java/lang/IllegalStateException"), msg);
}
static int counter(uint64_t event, int root) {
    struct perf_event_attr a = {0};
    a.size=sizeof(a); a.type=PERF_TYPE_HARDWARE; a.config=event;
    a.disabled=root==-1; a.inherit=0; a.exclude_hv=1;
    a.read_format=PERF_FORMAT_GROUP|PERF_FORMAT_TOTAL_TIME_ENABLED|PERF_FORMAT_TOTAL_TIME_RUNNING;
    return syscall(SYS_perf_event_open, &a, 0, -1, root, PERF_FLAG_FD_CLOEXEC);
}
JNIEXPORT void JNICALL Java_diagnostic_WorkerCounters_begin(JNIEnv *e, jclass cls) {
    if (leader!=-1) {errno=EBUSY; fail(e,"unfinished group"); return;}
    leader=counter(PERF_COUNT_HW_CPU_CYCLES,-1);
    if (leader<0) {fail(e,"open cycles");return;}
    follower=counter(PERF_COUNT_HW_INSTRUCTIONS,leader);
    if (follower<0) {fail(e,"open instructions");close(leader);leader=-1;return;}
    if (ioctl(leader,PERF_EVENT_IOC_ENABLE,PERF_IOC_FLAG_GROUP)<0) fail(e,"enable group");
}
JNIEXPORT jlongArray JNICALL Java_diagnostic_WorkerCounters_end(JNIEnv *e, jclass cls) {
    struct {uint64_t n, en, run, counts[2];} buf;
    if (ioctl(leader,PERF_EVENT_IOC_DISABLE,PERF_IOC_FLAG_GROUP)<0) {fail(e,"disable");return NULL;}
    ssize_t len=read(leader,&buf,sizeof(buf));
    close(follower);close(leader);leader=follower=-1;
    if(len!=(ssize_t)sizeof(buf)||buf.n!=2||buf.run==0) {errno=EIO;fail(e,"read group");return NULL;}
    jlong vals[]={syscall(SYS_gettid),sched_getcpu(),buf.counts[0],buf.counts[1],buf.en,buf.run};
    jlongArray out=(*e)->NewLongArray(e,6);
    if(out) (*e)->SetLongArrayRegion(e,out,0,6,vals);
    return out;
}
