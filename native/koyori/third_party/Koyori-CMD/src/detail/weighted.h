#pragma once
#include "dict.h"
#include <algorithm>
struct Unit {int id,alt;float gap,margin;};
// All costs in centi-edits. Margins come from greedy nonblank peaks.
struct Weights {int phones,confidence,miss,extra;};
constexpr Weights uniformCosts{0,0,100,100};
constexpr Weights kanaCosts{1,1,70,120};
inline float similarity(const Unit* a,int n,const uint8_t*w,Weights c){
 if(!n)return 0;
 int d[49]={},miss[49];
 for(int j=1;j<=*w;j++){
  miss[j]=c.miss-(c.phones&&weak[w[j]]?15:0);d[j]=d[j-1]+miss[j];
 }
 for(int i=0;i<n;i++){
  const Unit&u=a[i];
  int extra=c.extra-(c.confidence&&u.margin<.6f?30:0);
  int prev=d[0];d[0]+=extra;
  for(int j=1;j<=*w;j++){
   int sub=u.id==w[j]?0:100-c.phones*related[u.id][w[j]];
   if(c.confidence&&u.alt==w[j])sub=std::min(sub,u.gap<1?30:u.gap<2?55:85);
   int tmp=d[j];d[j]=std::min(prev+sub,std::min(tmp+extra,d[j-1]+miss[j]));prev=tmp;
  }
 }
 return 1.f-float(d[*w])/(100*std::max(n,int(*w)));
}
