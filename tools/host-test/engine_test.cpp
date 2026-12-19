#include "e70_core.h"
#include <cstdio>
#include <cmath>
#include <random>
#include <vector>
using namespace e70;
static float scene(float x,float y,int c,int W,int H){
  float u=x/W,v=y/H; float base=0.15f+0.5f*u;               // gradient
  if(u>0.4f&&u<0.6f&&v>0.3f&&v<0.7f) base=c==0?0.8f:(c==1?0.3f:0.1f);   // coloured box (sharp edges)
  else base*= (c==0?1.f:(c==1?0.95f:0.9f));
  if(((int)(x/6)+(int)(y/6))%2==0 && u<0.25f) base*=0.5f;   // fine checker
  return base;
}
int main(){
  const int W=512,H=384,N=6; float S=2e-3f,O=2e-5f;
  std::mt19937 rng(1); std::normal_distribution<float> nd(0,1);
  int black=64,white=1023;
  std::vector<std::vector<uint16_t>> fr(N,std::vector<uint16_t>(W*H));
  const int cc[4]={0,1,1,2};
  for(int k=0;k<N;k++){ float sx=(k%3)*0.4f, sy=(k/3)*0.3f;
    for(int y=0;y<H;y++)for(int x=0;x<W;x++){
      int c=cc[((y&1)<<1)|(x&1)]; float lin=scene(x+sx,y+sy,c,W,H);
      float sd=std::sqrt(S*lin+O); float v=lin+sd*nd(rng);
      float dn=v*(white-black)+black; if(dn<0)dn=0; if(dn>white)dn=white; fr[k][y*W+x]=(uint16_t)std::lround(dn);} }
  std::vector<const uint16_t*> ptr; for(auto&f:fr)ptr.push_back(f.data());
  // ground truth: sRGB-encoded clean demosaic-free scene (full-colour at each pixel)
  auto enc=[](float v){v=v<0?0:(v>1?1:v);return v<=0.0031308f?12.92f*v:1.055f*std::pow(v,1/2.4f)-0.055f;};
  struct Cfg{const char*n;float dn;float ns,no;int gamut;};
  Cfg cfgs[]={{"baseline (no model, dn=0)",0,0,0,0},{"noise model, dn=0",0,S,O,0},{"noise model, dn=1",1,S,O,0},{"noise model, dn=1.5",1.5f,S,O,0},{"no model, dn=1",1,0,0,0}};
  for(auto&cf:cfgs){
    Params p{}; p.w=W;p.h=H;p.rowStride=W;p.cfa=0;for(int i=0;i<4;i++)p.black[i]=black;p.white=white;
    p.neutral[0]=p.neutral[1]=p.neutral[2]=1;p.hasFm=0;p.x0=0;p.y0=0;p.cw=W;p.ch=H;p.scale=1;p.shade=nullptr;
    p.evBias=0;p.sharpen=0.45f;p.toneMap=0;p.minFrames=3;p.noiseS=cf.ns;p.noiseO=cf.no;p.denoise=cf.dn;p.gamut=cf.gamut;
    std::vector<uint8_t> out(W*H*4); int ref=0; int used=process(ptr.data(),N,p,out.data(),&ref);
    double se=0,sflat=0; long nflat=0,n=0; double reg[3]={0,0,0}; long rn[3]={0,0,0};
    for(int y=8;y<H-8;y++)for(int x=8;x<W-8;x++){ for(int c=0;c<3;c++){
        float t=enc(scene(x,y,c,W,H))*255.f; float d=out[(y*W+x)*4+c]-t; se+=d*d;n++;
        if(x>W*0.7f){sflat+=d*d;nflat++;} int r=(x<W*0.25f)?0:((x>W*0.38f&&x<W*0.62f)?1:2); reg[r]+=d*d;rn[r]++; } }
    printf("   checker=%.2f box=%.2f grad=%.2f\n",std::sqrt(reg[0]/rn[0]),std::sqrt(reg[1]/rn[1]),std::sqrt(reg[2]/rn[2])); printf("%-28s used=%d  PSNR=%.2f dB   flat-area RMS err=%.2f\n",cf.n,used,10*std::log10(255.0*255.0/(se/n)),std::sqrt(sflat/nflat));
  }
  // gamut sanity: neutral grey stays neutral with P3 and sRGB matrices (fm = sRGB->XYZ D50)
  float fm[9]={0.4360747f,0.3850649f,0.1430804f,0.2225045f,0.7168786f,0.0606169f,0.0139322f,0.0971045f,0.7141733f};
  for(int g=0;g<2;g++){
    Params p{}; p.w=W;p.h=H;p.rowStride=W;p.cfa=0;for(int i=0;i<4;i++)p.black[i]=black;p.white=white;
    p.neutral[0]=p.neutral[1]=p.neutral[2]=1;p.hasFm=1;for(int i=0;i<9;i++)p.fm[i]=fm[i];p.cw=W;p.ch=H;p.scale=1;p.sharpen=0;p.toneMap=0;p.minFrames=1;p.gamut=g;
    std::vector<uint16_t> grey(W*H,(uint16_t)(black+0.3f*(white-black))); const uint16_t*pp=grey.data();
    // saturated red-ish patch: R high, G,B low
    std::vector<uint16_t> red(W*H); for(int y=0;y<H;y++)for(int x=0;x<W;x++){int c=cc[((y&1)<<1)|(x&1)];red[y*W+x]=(uint16_t)(black+(c==0?0.6f:0.05f)*(white-black));}
    std::vector<uint8_t> o(W*H*4); process(&pp,1,p,o.data());
    printf("gamut=%d grey -> %d %d %d  |", g,o[(100*W+100)*4],o[(100*W+100)*4+1],o[(100*W+100)*4+2]);
    pp=red.data(); process(&pp,1,p,o.data());
    printf(" red -> %d %d %d\n",o[(100*W+100)*4],o[(100*W+100)*4+1],o[(100*W+100)*4+2]);
  }
  // scale=2 smoke test + odd params
  { Params p{}; p.w=W;p.h=H;p.rowStride=W;p.cfa=0;for(int i=0;i<4;i++)p.black[i]=black;p.white=white;p.neutral[0]=p.neutral[1]=p.neutral[2]=1;
    p.x0=128;p.y0=96;p.cw=256;p.ch=192;p.scale=2;p.sharpen=0.45f;p.toneMap=1;p.minFrames=3;p.noiseS=S;p.noiseO=O;p.denoise=1;
    std::vector<uint8_t> o(512*384*4); int u=process(ptr.data(),N,p,o.data()); printf("scale2+tonemap used=%d ok\n",u);}
}
