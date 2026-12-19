#include "e70_core.h"
#include <cstdio>
#include <cmath>
#include <vector>
using namespace e70;
int main(){
  const int W=256,H=64; int black=64,white=1023; const int cc[4]={0,1,1,2};
  // horizontal grey ramp in linear raw
  std::vector<uint16_t> f(W*H); for(int y=0;y<H;y++)for(int x=0;x<W;x++){ float lin=(x+0.5f)/W; f[y*W+x]=(uint16_t)(black+lin*(white-black)); }
  const uint16_t* pp=f.data();
  for(int look=0;look<3;look++){
    Params p{}; p.w=W;p.h=H;p.rowStride=W;p.cfa=0;for(int i=0;i<4;i++)p.black[i]=black;p.white=white;p.neutral[0]=p.neutral[1]=p.neutral[2]=1;
    p.cw=W;p.ch=H;p.scale=1;p.sharpen=0;p.toneMap=0;p.minFrames=1;p.look=look;
    std::vector<uint8_t> o(W*H*4); int u=process(&pp,1,p,o.data());
    int mono=1,maxTint=0; int prev=-1;
    for(int x=8;x<W-8;x++){ int r=o[(32*W+x)*4],g=o[(32*W+x)*4+1],b=o[(32*W+x)*4+2]; int gm=g; if(gm<prev-1)mono=0; prev=gm; maxTint=std::max(maxTint,std::max(abs(r-g),abs(b-g))); }
    printf("look %d used=%d  dark(x=12) %d,%d,%d  mid(x=128) %d,%d,%d  bright(x=244) %d,%d,%d  monotonic=%d  max grey tint=%d\n",look,u,
      o[(32*W+12)*4],o[(32*W+12)*4+1],o[(32*W+12)*4+2],o[(32*W+128)*4],o[(32*W+128)*4+1],o[(32*W+128)*4+2],o[(32*W+244)*4],o[(32*W+244)*4+1],o[(32*W+244)*4+2],mono,maxTint);
  }
}
