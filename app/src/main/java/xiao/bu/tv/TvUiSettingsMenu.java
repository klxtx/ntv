package xiao.bu.tv;
import android.os.Bundle;
import xiao.bu.tv.skin.TvUi;

/** One settings model for every theme; the renderer owns only its appearance. */
final class TvUiSettingsMenu implements TvUi.Events {
    interface Host {Bundle state();Bundle groups();void group(String id,boolean visible);void setting(String key,Object value);void source(int index);void navigate(String destination);
        /** 当前播放器的音轨/视轨列表（labels 已标 ● 选中态；index 与播放器轨道编号对应）。 */
        Bundle mediaTracks();
        /** 按播放器轨道编号切换音轨（action=audioTrack）或视轨（action=videoTrack）。 */
        void selectTrack(String action,int index);}
    private final Host host;private final TvUiMenu menu;
    private Bundle groupChoices;
    private int[] audioTrackIndices=new int[0];
    private int[] videoTrackIndices=new int[0];
    private static final String[] keys={"source","ratio","decode","timeout","channels","display","preferences","cast","version"};
    private static final String[] titles={"线路选择","画面比例","解码方式","超时换源","频道管理","显示设置","偏好设置","投屏到电视","版本信息"};
    TvUiSettingsMenu(Host host,TvUiMenu menu){this.host=host;this.menu=menu;}
    Bundle initial(){Bundle b=new Bundle();b.putStringArray("categories",titles);return b;}
    private static Bundle choices(String[] items,int selected){Bundle b=new Bundle();b.putStringArray("items",items);b.putInt("selected",selected);return b;}
    private static String check(String title,boolean checked){return title+(checked?" ●":" ○");}
    public Bundle options(int category){Bundle s=host.state();if(category<0||category>=keys.length)return choices(new String[0],-1);String key=keys[category];
        if("source".equals(key)){int count=s.getInt("sources");String[] rows=new String[count];for(int i=0;i<count;i++)rows[i]="线路"+(i+1);return choices(rows,s.getInt("source"));}
        if("ratio".equals(key)){String mode=s.getString("ratio");return choices(new String[]{"全屏显示","原始比例","16:9","4:3","填充"},"stretch".equals(mode)?0:"16:9".equals(mode)?2:"4:3".equals(mode)?3:"fill".equals(mode)?4:1);}
        if("decode".equals(key)){
            // 酷9 风格 8 项解码方式，选中项带 ● 标记，下方继续列出当前音视轨。
            final String[] presets={"系统解码","IJK硬解","IJK软解","EXO硬解","EXO软解","MPV硬解","MPV软解","自动解码"};
            int selected=s.getInt("decodePreset",7);
            java.util.ArrayList<String> rows=new java.util.ArrayList<String>();
            for(int i=0;i<presets.length;i++)rows.add(presets[i]+(i==selected?" ●":" ○"));
            audioTrackIndices=new int[0];videoTrackIndices=new int[0];
            try{
                Bundle t=host.mediaTracks();
                java.util.ArrayList<String> a=t.getStringArrayList("audio");
                java.util.ArrayList<Integer> ai=t.getIntegerArrayList("audioIndex");
                java.util.ArrayList<String> v=t.getStringArrayList("video");
                java.util.ArrayList<Integer> vi=t.getIntegerArrayList("videoIndex");
                if(a!=null&&ai!=null&&!a.isEmpty()){audioTrackIndices=new int[a.size()];for(int i=0;i<a.size();i++){audioTrackIndices[i]=ai.get(i);rows.add(a.get(i));}}
                if(v!=null&&vi!=null&&!v.isEmpty()){videoTrackIndices=new int[v.size()];for(int i=0;i<v.size();i++){videoTrackIndices[i]=vi.get(i);rows.add(v.get(i));}}
            }catch(Exception ignored){}
            return choices(rows.toArray(new String[rows.size()]),selected);
        }
        if("timeout".equals(key))return choices(new String[]{"关闭","5 秒换源","10 秒换源"},s.getInt("timeout")==5?1:s.getInt("timeout")==10?2:0);
        if("channels".equals(key)){
            groupChoices=host.groups();String[] names=groupChoices.getStringArray("names");boolean[] shown=groupChoices.getBooleanArray("visible");
            String[] rows=new String[names.length];for(int i=0;i<rows.length;i++)rows[i]=check(names[i],shown[i]);
            return choices(rows,-1);
        }
        if("display".equals(key))return choices(new String[]{check("屏显时间",s.getBoolean("clock")),check("显示网速",s.getBoolean("speed")),check("调试信息",s.getBoolean("debug")),check("播放进度",s.getBoolean("position")),"界面大小","HDR 模式","遥控器说明","媒体信息"},-1);
        if("preferences".equals(key)){
            // 测试频道：密码存在配置里就跟着显示；已加载（● 表示本次运行里有测试分组）
            String testLabel="测试频道";
            String testCode=s.getString("testCode");
            if(testCode!=null&&testCode.length()==4)testLabel+=" "+testCode;
            if(s.getInt("testGroups")>0)testLabel+=" ●";
            String vodLabel=s.getBoolean("vodEnabled")?"测试点播":"测试点播（64位包）";
            return choices(new String[]{check("开机自启",s.getBoolean("boot")),check("换台反转",s.getBoolean("reverse")),"界面主题","唱片界面","系统设置","网页管理","刷新频道","VS列表",testLabel,vodLabel,"清空缓存","退出应用"},-1);
        }
        if("cast".equals(key)){
            boolean casting=s.getBoolean("casting");
            String status=casting?"已投屏："+s.getString("castDevice"):"未投屏";
            String[] rows=casting
                    ? new String[]{status,"重新推送当前频道","音量 −","音量 ＋","停止投屏"}
                    : new String[]{status,"扫描并连接电视"};
            Bundle castChoices=choices(rows,-1);
            castChoices.putInt("firstEnabled",1); // 第0行是状态，不可点
            return castChoices;
        }
        String state=s.getString("updateState"),button=BuildConfig.FINAL_BUILD?"最终版（不再更新）":"checking".equals(state)?"正在检查…":"available".equals(state)||"ready".equals(state)?"更新至 "+s.getString("updateVersion"):"检查更新";
        // 版本信息页：第一行是版本号（不可点），下面依次是"关于APP"和检查更新。
        Bundle versionChoices=choices(new String[]{s.getString("version"),"关于APP",button},-1);
        versionChoices.putInt("firstEnabled",1);
        return versionChoices;
    }
    public void action(int category,int option){if(category<0||category>=keys.length)return;Bundle s=host.state();String key=keys[category];
        if("channels".equals(key)){
            if(groupChoices==null)options(category);String[] ids=groupChoices.getStringArray("ids");boolean[] shown=groupChoices.getBooleanArray("visible");
            if(option>=0&&option<ids.length)host.group(ids[option],!shown[option]);return;
        }
        if("cast".equals(key)){
            if(option==0)return; // 第0行状态不可点
            if(!host.state().getBoolean("casting")){go("cast");return;} // 未投屏：扫描连接
            if(option==1)go("cast-recast");       // 重新推送当前频道
            else if(option==2)go("cast-vol-down");
            else if(option==3)go("cast-vol-up");
            else if(option==4)go("cast-stop");    // 停止投屏
            return;
        }
        if(option<0||option>=("source".equals(key)?s.getInt("sources"):options(category).getStringArray("items").length))return;
        if("source".equals(key)){menu.dismiss();host.source(option);}
        else if("ratio".equals(key))host.setting("videoScaleMode",new String[]{"stretch","fit","16:9","4:3","fill"}[option]);
        else if("decode".equals(key)){
            if(option>=0&&option<8){host.setting("decodePreset",option);return;}
            int row=option-8;
            if(row<audioTrackIndices.length){menu.dismiss();host.selectTrack("audioTrack",audioTrackIndices[row]);}
            else{int v=row-audioTrackIndices.length;if(v>=0&&v<videoTrackIndices.length){menu.dismiss();host.selectTrack("videoTrack",videoTrackIndices[v]);}}
        }
        else if("timeout".equals(key))host.setting("autoSwitchSourceSeconds",option==1?5:option==2?10:0);
        else if("display".equals(key)){if(option==0)host.setting("showDateTime",!s.getBoolean("clock"));else if(option==1)host.setting("showNetworkSpeed",!s.getBoolean("speed"));else if(option==2)host.setting("showDebugInfo",!s.getBoolean("debug"));else if(option==3)host.setting("showPlaybackPosition",!s.getBoolean("position"));else go(option==4?"ui-size":option==5?"hdr":option==7?"media-info":"guide");}
        else if("preferences".equals(key)){if(option==0)host.setting("autoStart",!s.getBoolean("boot"));else if(option==1)host.setting("reverseKeys",!s.getBoolean("reverse"));else go(option==2?"styles":option==3?"radio-styles":option==4?"system-settings":option==5?"manage":option==6?"refresh-channels":option==7?"vs-list":option==8?"test-channels":option==9?"test-vod":option==10?"cache":"exit");}
        else{if(option==1)go("about"); // 关于APP
            else if(option==2){String state=s.getString("updateState");if(!"checking".equals(state)&&!"downloading".equals(state))host.navigate("available".equals(state)||"ready".equals(state)?"install-update":"update");}}
    }
    private void go(String where){menu.dismiss();host.navigate(where);}
    public void dismiss(){menu.dismiss();}
}
