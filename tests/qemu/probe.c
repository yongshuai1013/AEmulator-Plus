#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <errno.h>
#include <signal.h>
#include <setjmp.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <linux/fb.h>
static void fbtest(void){
  int f=open("/dev/graphics/fb0",O_RDWR); if(f<0){printf("fb open fail %d\n",errno);return;}
  struct fb_var_screeninfo v; struct fb_fix_screeninfo x; memset(&v,0,sizeof v); memset(&x,0,sizeof x);
  int r=ioctl(f,FBIOGET_VSCREENINFO,&v);
  printf("GETV rc=%d res=%ux%u virt=%ux%u off=%u,%u bpp=%u gray=%u R=%u/%u/%u G=%u/%u/%u B=%u/%u/%u T=%u/%u/%u nonstd=%u act=%u hw=%u,%u accel=%u pix=%u margins=%u,%u,%u,%u sync=%u,%u,%u vmode=%u rot=%u\n",
   r,v.xres,v.yres,v.xres_virtual,v.yres_virtual,v.xoffset,v.yoffset,v.bits_per_pixel,v.grayscale,
   v.red.offset,v.red.length,v.red.msb_right,v.green.offset,v.green.length,v.green.msb_right,v.blue.offset,v.blue.length,v.blue.msb_right,
   v.transp.offset,v.transp.length,v.transp.msb_right,v.nonstd,v.activate,v.height,v.width,v.accel_flags,v.pixclock,
   v.left_margin,v.right_margin,v.upper_margin,v.lower_margin,v.hsync_len,v.vsync_len,v.sync,v.vmode,v.rotate);
  r=ioctl(f,FBIOGET_FSCREENINFO,&x);
  printf("GETF rc=%d id=%.16s smem_start=%lx smem_len=%u type=%u aux=%u visual=%u xpan=%u ypan=%u ywrap=%u line=%u mmio=%lx,%u accel=%u\n",
   r,x.id,x.smem_start,x.smem_len,x.type,x.type_aux,x.visual,x.xpanstep,x.ypanstep,x.ywrapstep,x.line_length,x.mmio_start,x.mmio_len,x.accel);
  struct fb_var_screeninfo w=v; w.activate=FB_ACTIVATE_NOW;
  r=ioctl(f,FBIOPUT_VSCREENINFO,&w); printf("PUTV(echo) rc=%d errno=%d virt=%ux%u bpp=%u\n",r,r<0?errno:0,w.xres_virtual,w.yres_virtual,w.bits_per_pixel);
  w=v; w.yres_virtual=v.yres*2; w.activate=FB_ACTIVATE_NOW; r=ioctl(f,FBIOPUT_VSCREENINFO,&w);
  printf("PUTV(yres_virtual=2*yres) rc=%d errno=%d -> virt=%u\n",r,r<0?errno:0,w.yres_virtual);
  memset(&w,0,sizeof w); ioctl(f,FBIOGET_VSCREENINFO,&w); printf("GETV after: virt=%u bpp=%u\n",w.yres_virtual,w.bits_per_pixel);
  int offs[]={0,1,(int)v.yres,(int)v.yres*2,(int)v.yres*3};
  for(int i=0;i<5;i++){ struct fb_var_screeninfo p=v; p.yoffset=offs[i]; r=ioctl(f,FBIOPAN_DISPLAY,&p); printf("PAN yoffset=%d rc=%d errno=%d\n",offs[i],r,r<0?errno:0);}
  r=ioctl(f,FBIOBLANK,0); printf("BLANK rc=%d errno=%d\n",r,r<0?errno:0);
  unsigned vs=0; r=ioctl(f,FBIO_WAITFORVSYNC,&vs); printf("WAITVSYNC rc=%d errno=%d\n",r,r<0?errno:0);
  void*m=mmap(0,x.smem_len,PROT_READ|PROT_WRITE,MAP_SHARED,f,0); printf("MMAP smem_len rc=%s\n",m==MAP_FAILED?"FAIL":"ok");
  if(m!=MAP_FAILED){ void*m2=mmap(0,v.xres*v.yres*2*2,PROT_READ|PROT_WRITE,MAP_SHARED,f,0); printf("MMAP 2 pages 16bpp rc=%s\n",m2==MAP_FAILED?"FAIL":"ok"); }
}
static void pathtest(void){
  const char*p[]={"/cust/newfile","/cust/sub/newfile","/preload/newfile","/data/newfile","/system/newfile","/proc/self/newf","/dev/newdev","/sys/newsys","/./newdot","/../newdd","/zz/newfile","/etc/newetc","/oem/newoem","/exists_file/x","/mnt/sdcard/new","/cust","/tmp/aemu_probe_tmp","/persist/newp"};
  for(unsigned i=0;i<sizeof p/sizeof *p;i++){ int fd=open(p[i],O_CREAT|O_WRONLY,0644); printf("open %-22s -> %s%d\n",p[i],fd<0?"errno=":"fd>=0:",fd<0?errno:1); if(fd>=0)close(fd);}
  struct stat st; int r=mkdir("/cust/madedir",0755); printf("mkdir /cust/madedir -> %d errno=%d\n",r,r<0?errno:0);
  r=mkdir("/preload/madedir",0755); printf("mkdir /preload/madedir -> %d errno=%d\n",r,r<0?errno:0);
  r=rename("/cust/newfile","/cust/renamed"); printf("rename /cust/newfile -> /cust/renamed -> %d errno=%d\n",r,r<0?errno:0);
  r=stat("/cust/renamed",&st); printf("stat /cust/renamed -> %d\n",r);
}
static void mmtest(void){ int x; void*m=mmap(0,4096,PROT_READ,MAP_PRIVATE|MAP_ANONYMOUS,-1,0); printf("stack_hi=%#lx mmap_hi=%#lx\n",((unsigned long)&x)>>28,((unsigned long)m)>>28);}
static sigjmp_buf jb; static void on_segv(int s){ siglongjmp(jb,1);}
static void rietest(void){
  signal(SIGSEGV,on_segv);
  const int prots[]={PROT_READ|PROT_WRITE,PROT_READ,PROT_NONE,PROT_READ|PROT_EXEC,PROT_EXEC};
  const char*names[]={"rw-","r--","---","r-x","--x"};
  for(int k=0;k<5;k++){
    unsigned*m=mmap(0,4096,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
    m[0]=0xe3a0002a; m[1]=0xe12fff1e; /* mov r0,#42 ; bx lr */
    mprotect(m,4096,prots[k]);
    if(sigsetjmp(jb,1)==0){ int (*fn)(void)=(int(*)(void))m; printf("RIE call fresh %s page -> %d\n",names[k],fn()); } else printf("RIE call fresh %s page -> SIGSEGV\n",names[k]);
  }
}
#include <ucontext.h>
__attribute__((target("thumb"))) int thumb_target(void){ return 7; }
static void on_usr1(int s, siginfo_t*i, void*u){ ucontext_t*uc=u; uc->uc_mcontext.arm_pc=(unsigned long)&thumb_target; /* odd: bit0 = Thumb */ uc->uc_mcontext.arm_cpsr|=0x20; }
static void thumbtest(void){
  struct sigaction sa; memset(&sa,0,sizeof sa); sa.sa_sigaction=on_usr1; sa.sa_flags=SA_SIGINFO; sigaction(SIGUSR1,&sa,0);
  raise(SIGUSR1); /* after the handler the program "returns" to thumb_target with an odd PC and never comes back here */
  printf("THUMB returned normally (should not)\n");
}
int main(int c,char**v){ setvbuf(stdout,0,_IONBF,0); const char*m=c>1?v[1]:"all";
  if(!strcmp(m,"fb")||!strcmp(m,"all")) fbtest();
  if(!strcmp(m,"path")||!strcmp(m,"all")) pathtest();
  if(!strcmp(m,"mm")||!strcmp(m,"all")) mmtest();
  if(!strcmp(m,"rie")||!strcmp(m,"all")) rietest();
  if(!strcmp(m,"thumb")) thumbtest();
  return 0;}
