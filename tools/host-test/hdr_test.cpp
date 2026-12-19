#include "e70_core.h"
#include <cstdio>
#include <cmath>
#include <random>
#include <vector>
using namespace e70;
int main(){
  const int W=512,H=384,NL=5; float S=2e-3f,O=2e-5f; int black=64,white=1023;
  std::mt19937 rng(3); std::normal_distribution<float> nd(0,1);
  const int cc[4]={0,1,1,2};
  auto rad=[&](int x,int y){ return 0.3f+1.7f*((float)x/W); };   // 0.3 .. 2.0 (>1 clips in long frames)
  auto mk=[&](float expo,int k){ std::vector<uint16_t> f(W*H); float sx=(k%3)*0.4f;
    for(int y=0;y<H;y++)for(int x=0;x<W;x++){ float lin=std::min(1.f,rad((int)(x+sx),y)*expo);
      float v=lin+std::sqrt(S*lin+O)*nd(rng); float d=v*(white-black)+black; d=d<0?0:(d>white?white:d); f[y*W+x]=(uint16_t)std::lround(d);} return f; };
  std::vector<std::vector<uint16_t>> fr; for(int k=0;k<NL;k++)fr.push_back(mk(1.f,k)); fr.push_back(mk(0.25f,5));
  for(int withShort=0;withShort<2;withShort++){
    int n=NL+withShort; std::vector<const uint16_t*> ptr; for(int i=0;i<n;i++)ptr.push_back(fr[i].data());
    float gains[6]={1,1,1,1,1,4};
    Params p{}; p.w=W;p.h=H;p.rowStride=W;p.cfa=0;for(int i=0;i<4;i++)p.black[i]=black;p.white=white;
    p.neutral[0]=p.neutral[1]=p.neutral[2]=1;p.x0=0;p.y0=0;p.cw=W;p.ch=H;p.scale=1;p.sharpen=0.3f;p.toneMap=1;p.minFrames=3;
    p.noiseS=S;p.noiseO=O;p.denoise=1;p.frameGain=withShort?gains:nullptr;
    std::vector<uint8_t> out(W*H*4); std::vector<uint8_t> gm((W/4)*(H/4)*4,0); p.gainOut=gm.data(); int ref=0; int used=process(ptr.data(),n,p,out.data(),&ref);
    // luma over the top-brightness band: columns >60% (radiance 1.3..2.0)
    double sx=0,sy=0,sxx=0,syy=0,sxy=0; long m=0; int y=H/2;
    for(int x=(int)(W*0.62);x<W-8;x++){ double yv=0; for(int yy=y-20;yy<y+20;yy++) yv+=out[(yy*W+x)*4+1]; yv/=40; double xv=x;
      sx+=xv;sy+=yv;sxx+=xv*xv;syy+=yv*yv;sxy+=xv*yv;m++; }
    double cor=(sxy-sx*sy/m)/std::sqrt((sxx-sx*sx/m)*(syy-sy*sy/m)+1e-9);
    { int gy=(H/4)/2; auto G=[&](float fx){return (int)gm[(gy*(W/4)+(int)((W/4)*fx))*4];}; printf("gain map (0..255): x=15%% %d  x=45%% %d  x=70%% %d  x=95%% %d\n",G(.15f),G(.45f),G(.7f),G(.95f)); }
    printf("%s used=%d ref=%d  highlight ramp: luma %d->%d  correlation with true ramp=%.3f\n",withShort?"with short ":"long only  ",used,ref,
      out[(y*W+(int)(W*0.62))*4+1],out[(y*W+W-9)*4+1],cor);
  }
}
