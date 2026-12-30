#include "KoyoriCMD.h"
#include "detail/stream_runtime.h"
#include <new>
#include <cstring>
namespace koyoricmd {
#include "detail/weighted.h"
constexpr int symbols=sizeof(mcu::tokens)/sizeof(mcu::tokens[0]);
struct Engine::State {
    mcu::StreamLogitRecognizer net;
    Unit seq[96];
    int16_t pcm[160];
    int fill=0, n=0, prev=0, blank=0;
    uint64_t total=0;
};
Engine::Engine(Phrase* p,size_t capacity):dict_(p),capacity_(capacity) {
    static_assert(sizeof(State)<=sizeof(storage_), "Increase storage");
    static_assert(alignof(State)<=16);
    state_=new(storage_) State{};
    reset();
}
Engine::~Engine(){state_->~State();}
void Engine::fastMean(bool on){state_->net.fastMean(on);}
bool Engine::inSpeech() const {return state_->n!=0;}
void Engine::reset(){
    auto& s=*state_;
    s.net.reset();
    s.n=s.blank=s.fill=s.prev=0;
    s.total=0;
}
void Engine::clear(){used_=0;reset();}
bool Engine::threshold(float t){
    if(!(t>=0 && t<=1))return false;
    threshold_=t;
    return true;
}
static int vowel(int token){
    static constexpr const char* groups[]={"ぁあかがさざただなはばぱまゃやらわ","ぃいきぎしじちぢにひびぴみり","ぅうくぐすずつづぬふぶぷむゅゆるゔ","ぇえけげせぜてでねへべぺめれ","ぉおこごそぞとどのほぼぽもょよろ"};
    for(int v=0;v<5;v++)if(std::strstr(groups[v],mcu::tokens[token]))return 2+2*v;
    return 0;
}
bool Engine::add(uint16_t id,const char* reading){
    if(used_>=capacity_ || !reading)return false;
    Phrase phrase{};phrase.id=id;
    auto w=phrase.text;
    for(auto p=reinterpret_cast<const unsigned char*>(reading);*p;p+=3){
        if(*w>=48 || p[0]!=0xe3 || (p[1]&192)!=128 || (p[2]&192)!=128)return false;
        int cp=0x3000+((p[1]&63)<<6)+(p[2]&63);
        if(cp>=0x30a1 && cp<=0x30f6)cp-=0x60;
        // Orthographic kana absent from this model's 80-symbol inventory.
        switch(cp){
        case 0x3092:cp=0x304a;break; // を -> お
        case 0x3065:cp=0x305a;break; // づ -> ず
        case 0x3090:cp=0x3044;break; // ゐ -> い
        case 0x3091:cp=0x3048;break; // ゑ -> え
        case 0x308e:cp=0x308f;break; // ゎ -> わ
        case 0x3095:cp=0x304b;break;
        case 0x3096:cp=0x3051;break;
        }
        int token=0;
        if(cp==0x30fc && *w)token=vowel(w[*w]);
        else if(cp>=0x3041 && cp<=0x3096){
            const char kana[]={char(0xe3),char(128|((cp>>6)&63)),char(128|(cp&63)),0};
            for(int j=1;j<symbols;j++)if(!std::strcmp(kana,mcu::tokens[j])){token=j;break;}
        }
        if(!token)return false;
        ++w[0]; w[w[0]]=uint8_t(token);
    }
    if(!*w)return false;
    for(size_t j=0;j<used_;j++)if(!std::memcmp(w,dict_[j].text,*w+1))return false;
    dict_[used_++]=phrase;
    return true;
}
// Only expedite a complete reading if all matching prefixes share one intent.
bool Engine::unambiguous() const {
    const auto& s=*state_;
    if(s.n<3 || s.n>8)return false;
    bool found=false;
    int candidate=-1;
    for(size_t j=0;j<used_;++j){
        const auto& p=dict_[j];
        if(p.text[0]<s.n)continue;
        int i=0;
        while(i<s.n && p.text[i+1]==s.seq[i].id)++i;
        if(i!=s.n)continue;
        if(candidate>=0 && candidate!=p.id)return false;
        candidate=p.id;
        if(p.text[0]==s.n)found=true;
    }
    return found;
}
void Engine::decide(bool truncated){
    auto& s=*state_;
    float best=-100;
    uint16_t index=0;
    for(size_t i=0;i<used_;i++){
        float sim=similarity(s.seq,s.n,dict_[i].text,weighted_ ? kanaCosts : uniformCosts);
        if(sim>best){best=sim;index=uint16_t(i);}
    }
    char kana[289];
    for(int i=0;i<s.n;i++)std::memcpy(kana+i*3,mcu::tokens[s.seq[i].id],3);
    kana[3*s.n]=0;
    Result result{dict_[index].id,index,std::max(0.f,best),!truncated&&best>=threshold_,truncated,s.total,kana};
    s.n=s.blank=0;
    if(fn_)fn_(result,data_);
}
bool Engine::feed(const int16_t* mono,size_t samples){
    if(!used_ || (!mono && samples))return false;
    auto& s=*state_;
    auto emit=[&](const float* l){
        int id=int(std::max_element(l,l+symbols)-l);
        if(id){
            s.blank=0;
            int alt=id==1?2:1;
            for(int j=1;j<symbols;j++)if(j!=id && l[j]>l[alt])alt=j;
            Unit unit{id,alt,l[id]-l[alt],l[id]-std::max(l[0],l[alt])};
            if(id!=s.prev)s.seq[s.n++]=unit;
            else if(s.n && unit.margin>s.seq[s.n-1].margin)s.seq[s.n-1]=unit;
        }else if(s.n)++s.blank;
        if(s.n && (s.blank>=endpoint_ || s.n==96 || (quick_ && s.blank==12 && unambiguous())))decide(s.n==96);
        s.prev=id;
    };
    while(samples){
        size_t take=std::min(samples,size_t(160-s.fill));
        std::memcpy(s.pcm+s.fill,mono,take*2);
        mono+=take;s.fill+=int(take);samples-=take;
        if(s.fill==160){s.total+=160;s.net.add(s.pcm,160,emit);s.fill=0;}
    }
    return true;
}
bool Engine::finish(){
    static constexpr int16_t silence[160]={};
    if(!used_)return false;
    for(int i=0;i<80;i++)feed(silence,160);
    reset();return true;
}
}
