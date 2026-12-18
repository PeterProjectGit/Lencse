// Lencse ikonok: nagy felbontású, szuperszamplingolt renderelés (RGBA PPM-szerű nyers kimenet)
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
typedef struct { float r,g,b,a; } C4;
static float clampf(float x,float a,float b){return x<a?a:(x>b?b:x);}
static float smooth(float a,float b,float x){float t=clampf((x-a)/(b-a),0,1);return t*t*(3-2*t);}
static void hsv(float h,float s,float v,float*o){h=h-floorf(h);float r=fabsf(h*6-3)-1,g=2-fabsf(h*6-2),b=2-fabsf(h*6-4);
 r=clampf(r,0,1);g=clampf(g,0,1);b=clampf(b,0,1);o[0]=v*(1-s+s*r);o[1]=v*(1-s+s*g);o[2]=v*(1-s+s*b);}
static void rainbow(float x,float*o){for(int i=0;i<3;i++)o[i]=0.5f+0.5f*cosf(6.2831853f*(x+i*0.3333f));
 float m=fmaxf(o[0],o[2]);float ov=fmaxf(0,o[1]-m);o[1]-=ov*0.55f;o[2]+=ov*0.25f;o[0]+=ov*0.15f;}
static float hash(float x,float y){float h=sinf(x*127.1f+y*311.7f)*43758.5453f;return h-floorf(h);}
static float vnoise(float x,float y){float ix=floorf(x),iy=floorf(y),fx=x-ix,fy=y-iy;float ux=fx*fx*(3-2*fx),uy=fy*fy*(3-2*fy);
 float a=hash(ix,iy),b=hash(ix+1,iy),c=hash(ix,iy+1),d=hash(ix+1,iy+1);return (a+(b-a)*ux)+((c+(d-c)*ux)-(a+(b-a)*ux))*uy;}

// Mandelbrot "csikóhal" spirál
static void mandel(float qx,float qy,float*o){
 double cx=-0.743643887037151+qx*0.0019, cy=0.131825904205330+qy*0.0019;
 double x=0,y=0;int n=0;const int N=700;
 for(;n<N;n++){double xx=x*x-y*y+cx;y=2*x*y+cy;x=xx;if(x*x+y*y>256)break;}
 if(n>=N){o[0]=0.02f;o[1]=0.01f;o[2]=0.06f;return;}
 float sn=n-log2f(log2f((float)(x*x+y*y)))+4.0f;
 rainbow(sn*0.035f+0.80f,o);
 float k=0.42f+0.58f*(0.5f+0.5f*sinf(sn*0.33f));
 for(int i=0;i<3;i++)o[i]*=k;
}
// pszichedelikus csíkos Julia
static void julia(float px,float py,float*o){
 float x=px*1.15f,y=py*1.15f; float cr=-0.8f,ci=0.156f;int n=0;const int N=220;
 for(;n<N;n++){float xx=x*x-y*y+cr;y=2*x*y+ci;x=xx;if(x*x+y*y>64)break;}
 if(n>=N){o[0]=0.08f;o[1]=0.02f;o[2]=0.15f;return;}
 float sn=n-log2f(log2f(fmaxf(x*x+y*y,1.0001f)));
 float b=sn*0.11f; b=b-floorf(b);
 rainbow(sn*0.045f+0.1f,o);
 float m=smooth(0,0.08f,b)*(0.65f+0.35f*b);
 for(int i=0;i<3;i++)o[i]*=m*1.1f;
}

static void space_bg(float x,float y,float*o){ // x,y in -1..1
 float r=sqrtf(x*x+y*y);
 float c0[3]={0.10f,0.04f,0.18f},c1[3]={0.012f,0.01f,0.03f};
 float t=smooth(0,1.25f,r);
 for(int i=0;i<3;i++)o[i]=c0[i]*(1-t)+c1[i]*t;
 float n=vnoise(x*3+5,y*3+1)*0.6f+vnoise(x*7,y*7)*0.4f;
 float pk[3]={0.9f,0.2f,0.6f},cy[3]={0.1f,0.6f,0.9f};
 float w=smooth(0.45f,0.9f,n)*(1-t)*0.22f;
 for(int i=0;i<3;i++)o[i]+= (x>0?cy[i]:pk[i])*w*0.6f + pk[i]*w*0.4f*(y>0);
 float s=hash(floorf(x*160),floorf(y*160)); if(s>0.9965f){float b=(s-0.9965f)/0.0035f; for(int i=0;i<3;i++)o[i]+=b*0.8f;}
}

// üveglencse a fraktállal (előtér, átlátszó háttérrel)
static C4 lens(float x,float y,int variant){ // x,y: -1..1 a rétegben
 C4 out={0,0,0,0};
 float R=0.56f; // a réteg 108 dp-jéből ~30 dp sugár → biztonsági zónán belül
 float r=sqrtf(x*x+y*y);
 float ang=atan2f(y,x);
 // árnyék
 float sh=expf(-powf(fmaxf(0,sqrtf(x*x+(y-0.05f)*(y-0.05f))-R*0.96f)/0.05f,2.0f));
 if(r>R){ out.a=sh*0.55f; return out; }
 float col[3];
 float Ri=R*0.80f;
 if(r>Ri){ // gyűrű: sötét fém, irizáló peremekkel
   float u=(r-Ri)/(R-Ri);
   float base=0.16f+0.34f*powf(0.5f+0.5f*cosf(ang*2-2.2f),4.0f)+0.10f*powf(0.5f+0.5f*cosf(ang*2+0.9f),6.0f);
   col[0]=col[1]=col[2]=base; col[2]+=0.03f;
   float hc[3]; hsv(ang/6.2831853f+0.15f,0.9f,1.0f,hc);
   float e1=expf(-powf((u-0.04f)/0.05f,2)), e2=expf(-powf((u-0.96f)/0.05f,2));
   for(int i=0;i<3;i++)col[i]+=hc[i]*(e1*1.2f+e2*1.0f);
   // finom rovátka
   float k=0.5f+0.5f*sinf(ang*90); for(int i=0;i<3;i++)col[i]*=0.9f+0.1f*k*smooth(0.3f,0.7f,u);
   float a=clampf((R-r)*512.0f,0,1); float sa=sh*0.55f*(1-a); float A=a+sa;
   out.r=col[0]*a/A; out.g=col[1]*a/A; out.b=col[2]*a/A; out.a=A;
   return out;
 }
 // belső lencse: gömbi fénytörés + kromatikus aberráció
 float qx=x/Ri,qy=y/Ri; float q2=qx*qx+qy*qy; float z=sqrtf(fmaxf(0,1-q2));
 float ch[3];
 for(int c=0;c<3;c++){
   float k=1.0f+(0.42f+0.03f*(c-1))*(1-z);
   float sx=qx*k, sy=qy*k;
   float rx=sx*0.866f-sy*0.5f, ry=sx*0.5f+sy*0.866f;
   float o3[3];
   if(variant==0) mandel(rx,ry,o3); else julia(rx*0.9f,ry*0.9f,o3);
   ch[c]=o3[c];
 }
 col[0]=ch[0];col[1]=ch[1];col[2]=ch[2];
 // belső árnyék a perem felé, mélység
 float shade=0.55f+0.45f*powf(z,0.6f);
 for(int i=0;i<3;i++)col[i]*=shade;
 // fresnel perem (cián/rózsaszín)
 float fr=powf(1-z,3.0f);
 float rim[3]; hsv(ang/6.2831853f+0.55f,0.7f,1.0f,rim);
 for(int i=0;i<3;i++)col[i]+=rim[i]*fr*0.55f;
 // nagy, puha csillanás bal fent + éles kis fény
 float hx=qx+0.38f,hy=qy-0.42f; float hl=expf(-(hx*hx*3.0f+hy*hy*6.0f)/0.18f);
 float hx2=qx+0.30f,hy2=qy-0.52f; float gl=expf(-(hx2*hx2+hy2*hy2)/0.0025f);
 float rx2=qx-0.42f,ry2=qy+0.45f; float lo=expf(-(rx2*rx2*4+ry2*ry2*2)/0.12f);
 for(int i=0;i<3;i++)col[i]=col[i]+(1-col[i])*(hl*0.55f+gl*0.9f)+lo*0.12f;
 out.r=col[0];out.g=col[1];out.b=col[2];out.a=1;
 return out;
}

// irizáló íriszlamellák (Holo)
static C4 aperture(float x,float y){
 C4 o={0,0,0,0}; float R=0.58f; float r=sqrtf(x*x+y*y); float ang=atan2f(y,x);
 float sh=expf(-powf(fmaxf(0,r-R*0.97f)/0.05f,2)); if(r>R){o.a=sh*0.5f;return o;}
 int NB=7; float rot=0.35f;
 // nyílás: szabályos hétszög, kissé elforgatva
 float a2=ang+rot; float seg=6.2831853f/NB; float am=fmodf(a2+100*seg,seg)-seg*0.5f;
 float poly=cosf(seg*0.5f)/cosf(am)*0.20f;
 float col[3];
 if(r<poly){ float g=1-r/poly; col[0]=0.01f+0.05f*g; col[1]=0.005f; col[2]=0.03f+0.08f*g;
   float gx=x+0.05f,gy=y-0.06f; float gl=expf(-(gx*gx+gy*gy)/0.0009f); for(int i=0;i<3;i++)col[i]+=gl*0.9f;
 } else {
   // melyik lamella? spirális elrendezés
   float b=floorf((a2 - logf(r/poly)*1.25f)/seg+100.0f); float fb=b - floorf(b/NB)*NB;
   float t=(a2 - logf(r/poly)*1.25f)/seg; t=t-floorf(t);
   float hc[3]; hsv(fb/NB*0.9f + r*0.8f + t*0.25f,0.75f,1.0f,hc);
   float ed=smooth(0.0f,0.06f,t)*smooth(1.0f,0.92f,t);
   float shine=0.35f+0.65f*powf(0.5f+0.5f*cosf(ang*2+1.2f+fb),2);
   for(int i=0;i<3;i++)col[i]=hc[i]*(0.25f+0.6f*shine)*(0.35f+0.65f*ed);
   float rim=expf(-powf((r-R*0.985f)/0.02f,2)); float rc[3]; hsv(ang/6.28f,0.8f,1,rc); for(int i=0;i<3;i++)col[i]+=rc[i]*rim*0.8f;
 }
 float qx=x/R,qy=y/R; float hx=qx+0.35f,hy=qy-0.45f; float hl=expf(-(hx*hx*3+hy*hy*6)/0.2f);
 for(int i=0;i<3;i++)col[i]=col[i]+(1-col[i])*hl*0.35f;
 o.r=col[0];o.g=col[1];o.b=col[2];{float a=clampf((R-r)*512,0,1); float A=a+sh*0.5f*(1-a); o.r*=a/A;o.g*=a/A;o.b*=a/A;o.a=A;}
 return o;
}

// Trip előtér: üveges „szem” fekete pupillával
static C4 eye(float x,float y){
 C4 o={0,0,0,0}; float R=0.34f; float r=sqrtf(x*x+y*y); float ang=atan2f(y,x);
 float sh=expf(-powf(fmaxf(0,r-R*0.95f)/0.06f,2)); if(r>R){o.a=sh*0.6f;return o;}
 float col[3]; float q=r/R; float z=sqrtf(fmaxf(0,1-q*q));
 if(q<0.55f){ col[0]=0.01f;col[1]=0.0f;col[2]=0.02f; float rc[3]; hsv(ang/6.28f+0.3f,1,1,rc); float ring=expf(-powf((q-0.5f)/0.05f,2)); for(int i=0;i<3;i++)col[i]+=rc[i]*ring*0.8f; }
 else { float u=(q-0.55f)/0.45f; float base=0.92f-0.25f*u; col[0]=col[1]=col[2]=base; float rc[3]; hsv(ang/6.28f,0.6f,1,rc); for(int i=0;i<3;i++)col[i]=col[i]*0.75f+rc[i]*0.25f*u; }
 float hx=x/R+0.35f,hy=y/R-0.4f; float hl=expf(-(hx*hx*3+hy*hy*6)/0.15f); float gx=x/R+0.25f,gy=y/R-0.25f; float gl=expf(-(gx*gx+gy*gy)/0.004f);
 for(int i=0;i<3;i++)col[i]=col[i]+(1-col[i])*(hl*0.5f+gl);
 o.r=col[0];o.g=col[1];o.b=col[2];{float a=clampf((R-r)*512,0,1); float A=a+sh*0.6f*(1-a); o.r=col[0]*a/A;o.g=col[1]*a/A;o.b=col[2]*a/A;o.a=A;}
 return o;
}

int main(int argc,char**argv){
 const char*mode=argv[1]; int S=atoi(argv[2]); int SS=3;
 FILE*f=fopen(argv[3],"wb"); fprintf(f,"%d %d\n",S,S);
 unsigned char*row=malloc(S*4);
 for(int py=0;py<S;py++){ for(int px=0;px<S;px++){
   float acc[4]={0,0,0,0};
   for(int sy=0;sy<SS;sy++)for(int sx=0;sx<SS;sx++){
     float x=((px+(sx+0.5f)/SS)/S)*2-1, y=-(((py+(sy+0.5f)/SS)/S)*2-1);
     float c[3]; C4 o;
     if(!strcmp(mode,"space")){ space_bg(x,y,c); acc[0]+=c[0];acc[1]+=c[1];acc[2]+=c[2];acc[3]+=1; }
     else if(!strcmp(mode,"tripbg")){ julia(x*0.95f,y*0.95f,c); acc[0]+=c[0];acc[1]+=c[1];acc[2]+=c[2];acc[3]+=1; }
     else if(!strcmp(mode,"holobg")){ float r=sqrtf(x*x+y*y); float t=smooth(0,1.3f,r); c[0]=0.06f*(1-t)+0.01f; c[1]=0.03f*(1-t)+0.008f; c[2]=0.10f*(1-t)+0.02f; acc[0]+=c[0];acc[1]+=c[1];acc[2]+=c[2];acc[3]+=1; }
     else {
       if(!strcmp(mode,"lens")) o=lens(x,y,0); else if(!strcmp(mode,"lens2")) o=lens(x,y,1);
       else if(!strcmp(mode,"aperture")) o=aperture(x,y); else if(!strcmp(mode,"eye")) o=eye(x,y);
       else { // mono: fehér körgyűrű + belső kör
         float r=sqrtf(x*x+y*y); float a=0; if(r<0.56f&&r>0.45f)a=1; if(r<0.30f&&r>0.22f)a=1; o.r=o.g=o.b=0; o.a=a; }
       acc[0]+=o.r*o.a;acc[1]+=o.g*o.a;acc[2]+=o.b*o.a;acc[3]+=o.a;
     }
   }
   float a=acc[3]/(SS*SS);
   for(int i=0;i<3;i++){ float v=a>0?acc[i]/acc[3]:0; v=powf(clampf(v,0,1),1/1.0f); row[px*4+i]=(unsigned char)(v*255+0.5f);} 
   row[px*4+3]=(unsigned char)(clampf(a,0,1)*255+0.5f);
 } fwrite(row,1,S*4,f);}
 fclose(f); return 0;
}
