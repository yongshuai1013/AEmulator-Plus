#define _GNU_SOURCE
#include <stdio.h>
#include <string.h>
#include <fcntl.h>
#include <errno.h>
#include <signal.h>
#include <unistd.h>
#include <time.h>
#include <sys/mman.h>
#include <sys/ioctl.h>
#include <stdint.h>
struct bwr{ long write_size,write_consumed; unsigned long write_buffer; long read_size,read_consumed; unsigned long read_buffer; };
struct bver{ int protocol_version; };
static volatile int ran; static void h(int s){ ran++; }
static long ms(void){ struct timespec t; clock_gettime(CLOCK_MONOTONIC,&t); return t.tv_sec*1000+t.tv_nsec/1000000; }
int main(void){ setvbuf(stdout,0,_IONBF,0);
  int fd=open("/dev/binder",O_RDWR|O_CLOEXEC); printf("open /dev/binder fd>=0:%d\n",fd>=0);
  struct bver v={0}; int r=ioctl(fd,_IOWR('b',9,struct bver),&v); printf("BINDER_VERSION rc=%d v=%d\n",r,v.protocol_version);
  mmap(0,128*1024,PROT_READ,MAP_PRIVATE|MAP_NORESERVE,fd,0);
  int mt=4; ioctl(fd,_IOW('b',5,int),&mt);
  signal(SIGALRM,h);
  for(int i=0;i<2;i++){
    unsigned buf[64]; memset(buf,0,sizeof buf); struct bwr b={0,0,0,sizeof buf,0,(unsigned long)buf};
    ran=0; alarm(i==0?2:1); long t0=ms();
    r=ioctl(fd,_IOWR('b',1,struct bwr),&b); long t1=ms();
    printf("call%d: rc=%d errno=%d read_consumed=%ld first_cmd=0x%x handler_ran=%d elapsed_ms~%ld\n",i,r,r<0?errno:0,b.read_consumed,buf[0],ran,(t1-t0+250)/500*500);
  }
  return 0; }
