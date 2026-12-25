package com.smbplayer.tv;

import android.content.*;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.videolan.libvlc.*;

final class MusicViewer implements AutoCloseable {
    private final MainActivity host;
    private final List<MainActivity.Entry> songs;
    private final List<MainActivity.Entry> sidecars;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final FrameLayout screen;
    private final FrameLayout root;
    private final LinearLayout body, info, top, controls;
    private final FrameLayout rightPane;
    private final LinearLayout queuePanel;
    private final Runnable fitPane;
    private final Button paneSwap;
    private final FrameLayout paneSwapBar;
    private final FrameLayout page;
    // Portrait pages an album column against a content column; landscape shows both side by side.
    private final LinearLayout leftColumn, tabColumn, tabRow, volumeRow, bottomControls, chrome;
    private final TextView tabLyrics, tabQueue, tabManage, emptyLabel;
    private final LinearLayout emptyPanel;
    private final Button newLyricButton;
    private final SeekBar volumeBar;
    private LinearLayout pagerDots;
    private View pageDot0, pageDot1;
    private final Runnable fitCover;
    private final FrameLayout.LayoutParams lyricSpace, queueSpace;
    private Button previousButton, nextButton;
    private boolean narrow, pagerSwipe;
    private boolean dotsTouch;
    private boolean gestureArea;
    private int pagerPage, contentTab;
    private boolean queuePageJump;
    private float downX, downY;
    private boolean panesSwapped;
    private final TextView title, artist, time, bufferingRate;
    private final ImageView cover, artworkBackground;
    private final Paint discPaint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final android.animation.ValueAnimator coverRotation;
    private float coverAngle;
    private final LyricsPanel lyricsView;
    private final ListView queueView;
    private final SeekBar progress;
    private final Button play, stop, follow, modes, queueButton;
    private Button backButton;
    // The transport bar never hides: it is part of the layout instead of an overlay that comes and goes.
    private boolean queueOpen, controlsShown=true;
    private final Set<Integer> heldKeys=new HashSet<>();
    private boolean touchActive;
    private boolean lyricTouch;
    private long exitAt;
    private long cacheDuration, lastCacheRefresh;
    private List<long[]> cacheRanges = Collections.emptyList();
    private boolean coverAvailable, coverPlaying;
    private final DownloadRate downloadRate=new DownloadRate();
    private long bufferingSince;
    private final Map<String,String> songTitles=new HashMap<>(),songArtists=new HashMap<>();
    private List<Lyrics.Line> lyrics = Collections.emptyList();
    private boolean lyricsSynced = true;
    private List<Lyrics.Line> fileLyrics = Collections.emptyList();
    private EmbeddedLyrics.Result embeddedLyrics;
    private MainActivity.Entry lrcEntry;
    private LyricsManagerView lyricsManager;
    private boolean managerOpen;
    private View managerFocusReturn;
    private MusicPlaybackService playback;
    private MusicPlaybackService.Source source;
    private boolean stopped, privatePlayback;
    private long lastDuration;
    private boolean bound;
    private final MusicPlaybackService.Listener playbackListener=new MusicPlaybackService.Listener(){
        @Override public void onTrack(){
            if(closed)return;
            if(!playback.hasQueue()){showStopped();return;}
            source=playback.source();privatePlayback=playback.privatePlayback();
            songs.clear();songs.addAll(playback.songs());
            sidecars.clear();sidecars.addAll(playback.sidecars());
            index=playback.index();mode=playback.mode();
            loadTrack();
        }
        @Override public void onStopped(){showStopped();}
        @Override public void onEvent(MediaPlayer.Event event){
            if(closed)return;
            player=playback.player();server=playback.server();paused=playback.paused();ended=playback.ended();
            host.updateIcon(play,paused?"play":"pause",paused?"播放":"暂停");
            root.setKeepScreenOn(!paused);
            if(event.type==MediaPlayer.Event.EncounteredError)artist.setText("无法播放");
            if(event.type==MediaPlayer.Event.Playing){
                clearBufferingRate();updateCoverPlayback(!paused);scheduleHide();
            }else if(event.type==MediaPlayer.Event.Paused){
                clearBufferingRate();updateCoverPlayback(false);cancelAutoHide();
            }else if(event.type==MediaPlayer.Event.Buffering){
                boolean waiting=!paused&&event.getBuffering()<100f;
                if(waiting&&bufferingSince==0)bufferingSince=SystemClock.elapsedRealtime();
                if(!waiting)clearBufferingRate();
                updateCoverPlayback(!paused&&!waiting);
            }
        }
    };
    private final ServiceConnection playbackConnection=new ServiceConnection(){
        @Override public void onServiceConnected(ComponentName name,IBinder binder){
            if(closed||stopped)return;
            playback=((MusicPlaybackService.LocalBinder)binder).service();
            playback.listen(playbackListener);
            if(Objects.equals(playback.url(),songs.get(index).url)&&playback.hasQueue()){
                source=playback.source();privatePlayback=playback.privatePlayback();
            }else playback.mode(mode);
            playback.playQueue(songs,sidecars,index,source,privatePlayback);
        }
        @Override public void onServiceDisconnected(ComponentName name){
            playback=null;player=null;server=null;setPaused(true);
        }
    };
    private MediaPlayer player;
    private SmbPlaybackServer server;
    private int index, generation, activeLine=-1, lyricCursor=-1, mode;
    private long lyricTime=-1, lyricSeekTarget=-1, lyricSeekStarted;
    private boolean dragging, automatic=true, paused, ended, closed;
    private Runnable lyricHold;
    private int lyricHoldIndex=-1;
    private Future<?> job;
    private static final long FOLLOW_RESUME_DELAY=8000;
    private final Runnable resumeFollow=new Runnable(){
        @Override public void run(){
            if(closed||queueOpen||lyricCursor>=0||automatic)return;
            setFollowing(true);
        }
    };
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if(closed)return;
            MediaPlayer active=activePlayer();
            if(active!=null) {
                long reported=active.getTime(), position=Math.max(0,reported), length=active.getLength();
                if(length>0)lastDuration=length;
                long shown=position;
                if(!dragging){int value=length>0?(int)(shown*1000/length):0;if(progress.getProgress()!=value)progress.setProgress(value);}
                progress.setEnabled(active.isSeekable()&&length>0);
                refreshCache(position, length);
                String label=labelTime(shown)+" / "+labelTime(length);
                if(!label.contentEquals(time.getText()))time.setText(label);
                updateLyricClock(reported);
                syncVolumeBar();
            }
            ui.postDelayed(this,180);
        }
    };

    MusicViewer(MainActivity host,List<MainActivity.Entry> songs,List<MainActivity.Entry> sidecars,int index) {
        this.host=host;this.songs=new ArrayList<>(songs);this.sidecars=new ArrayList<>(sidecars);this.index=index;
        mode=host.musicLoopMode();
        source=MusicPlaybackService.Source.from(host.musicContext());privatePlayback=host.isPrivatePlayback();
        screen=new FrameLayout(host);
        screen.setBackgroundColor(0xff121212);
        artworkBackground=new ImageView(host);
        artworkBackground.setScaleType(ImageView.ScaleType.CENTER_CROP);
        artworkBackground.setColorFilter(0xb8000000);
        artworkBackground.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        screen.addView(artworkBackground,new FrameLayout.LayoutParams(-1,-1));
        root=new FrameLayout(host){
            @Override public boolean dispatchTouchEvent(MotionEvent event){
                int action=event.getActionMasked();
                if(action==MotionEvent.ACTION_DOWN){
                    if(controlsShown&&backButton!=null&&inView(backButton,event.getX(),event.getY())){
                        host.closeMediaViewer();
                        return true;
                    }
                    // The dots are small and sit under the overlays, so the pager tap is resolved here.
                    dotsTouch=pagerDots!=null&&pagerDots.getVisibility()==View.VISIBLE&&!queueOpen
                            &&inView(pagerDots,event.getX(),event.getY());
                    lyricTouch=lyricsView!=null&&lyricsView.getVisibility()==View.VISIBLE&&!queueOpen
                            &&event.getY()>=host.dp(70)
                            &&inView(lyricsView,event.getX(),event.getY());
                    // Drags that start on the progress bar, the volume bar or the keys must not turn pages.
                    gestureArea=!onControl(event.getX(),event.getY());
                    downX=event.getX();downY=event.getY();pagerSwipe=false;
                    touchActive=true;
                    cancelAutoHide();
                }else if(action==MotionEvent.ACTION_MOVE&&narrow&&gestureArea&&!pagerSwipe){
                    // A mostly horizontal drag belongs to the pager, not to the lyric scroller.
                    float dx=event.getX()-downX,dy=event.getY()-downY;
                    if(Math.abs(dx)>host.dp(26)&&Math.abs(dx)>Math.abs(dy)*1.8f){pagerSwipe=true;lyricTouch=false;}
                }else if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
                    touchActive=false;
                    if(action==MotionEvent.ACTION_UP&&dotsTouch&&!pagerSwipe
                            &&Math.abs(event.getX()-downX)<=host.dp(20)&&Math.abs(event.getY()-downY)<=host.dp(20)){
                        dotsTouch=false;
                        scheduleHide();
                        switchPage(pagerPage==0?1:-1);
                        return true;
                    }
                    dotsTouch=false;
                    scheduleHide();
                }
                if(pagerSwipe){
                    if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
                        pagerSwipe=false;
                        float travel=event.getX()-downX;
                        if(action==MotionEvent.ACTION_UP&&Math.abs(travel)>host.dp(44))switchPage(travel<0?1:-1);
                    }
                    return true;
                }
                if(lyricTouch&&lyricsView!=null){
                    // The panel works in its own coordinates, so shift the event before handing it over.
                    MotionEvent local=MotionEvent.obtain(event);
                    int[] lyric=new int[2],rootAt=new int[2];
                    lyricsView.getLocationInWindow(lyric);
                    root.getLocationInWindow(rootAt);
                    local.setLocation(event.getX()-(lyric[0]-rootAt[0]),event.getY()-(lyric[1]-rootAt[1]));
                    boolean handled=lyricsView.dispatchTouchEvent(local);
                    local.recycle();
                    if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL)lyricTouch=false;
                    return handled;
                }
                return super.dispatchTouchEvent(event);
            }
        };
        root.setPadding(host.dp(24),host.dp(8),host.dp(24),host.dp(10));
        // The player keeps the system status bar, unlike the video screen.
        root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        root.setFocusable(false);
        body=new LinearLayout(host);body.setGravity(Gravity.CENTER);
        page=new FrameLayout(host);
        page.setClipChildren(false);
        root.addView(body,new FrameLayout.LayoutParams(-1,-1));
        chrome=new LinearLayout(host);
        chrome.setOrientation(LinearLayout.VERTICAL);
        chrome.setFocusable(false);
        chrome.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        top=new LinearLayout(host);
        // The header bar must not eat taps: the tabs sit on the same line and are handled by the page.
        top.setClickable(false);top.setFocusable(false);
        backButton=host.iconButton("back","返回目录",host::closeMediaViewer);
        top.addView(backButton);
        chrome.addView(top);
        chrome.addView(new Space(host),new LinearLayout.LayoutParams(1,0,1));
        bottomControls=new LinearLayout(host);
        bottomControls.setOrientation(LinearLayout.VERTICAL);
        chrome.addView(bottomControls,new LinearLayout.LayoutParams(-1,-2));
        leftColumn=new LinearLayout(host);
        leftColumn.setOrientation(LinearLayout.VERTICAL);
        leftColumn.setGravity(Gravity.CENTER);
        // Leaves the corner free for the back key that floats over the column.
        leftColumn.setPadding(0,host.dp(50),0,0);
        // Volume lives at the head of the album column and stays on screen at all times. It sits
        // on the same left edge as the back key, with no icon in front of the track.
        volumeRow=new LinearLayout(host);
        volumeRow.setOrientation(LinearLayout.HORIZONTAL);
        volumeRow.setGravity(Gravity.CENTER_VERTICAL);
        volumeRow.setPadding(0,0,host.dp(6),0);
        volumeBar=new SeekBar(host);
        volumeBar.setId(View.generateViewId());
        volumeBar.setMax(20);
        volumeBar.setProgress(Math.round(VolumeControl.percent(host)/5f));
        volumeBar.setPadding(host.dp(8),host.dp(4),host.dp(8),host.dp(4));
        volumeBar.setThumbTintList(android.content.res.ColorStateList.valueOf(0xff69e1f3));
        volumeBar.setProgressDrawable(host.tvProgressTrack());
        volumeBar.setContentDescription("音量");
        // A seek bar paints its own track, so it needs an explicit highlight to show the remote is on it.
        volumeBar.setBackground(focusFrame(host.dp(9)));
        volumeRow.addView(volumeBar,new LinearLayout.LayoutParams(0,host.dp(34),1));
        volumeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar bar){}
            public void onStopTrackingTouch(SeekBar bar){}
            public void onProgressChanged(SeekBar bar,int position,boolean user){
                if(user)VolumeControl.setPercent(host,position*5);
                syncVolumeBar();
            }
        });
        leftColumn.addView(volumeRow,new LinearLayout.LayoutParams(-1,host.dp(44)));
        info=new LinearLayout(host);info.setOrientation(LinearLayout.VERTICAL);info.setGravity(Gravity.CENTER);
        cover=new ImageView(host){
            @Override protected void onDraw(Canvas canvas){
                int save=canvas.save();
                canvas.rotate(coverAngle,getWidth()/2f,getHeight()/2f);
                super.onDraw(canvas);
                canvas.restoreToCount(save);
                // A dark rim turns the rounded artwork into a record.
                float radius=Math.min(getWidth(),getHeight())/2f;
                if(radius<=0)return;
                float rim=radius*0.095f;
                discPaint.setStyle(Paint.Style.STROKE);
                discPaint.setStrokeWidth(rim);
                discPaint.setColor(0xf0151819);
                canvas.drawCircle(getWidth()/2f,getHeight()/2f,radius-rim/2f,discPaint);
            }
        };
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setContentDescription("专辑封面");
        android.graphics.drawable.GradientDrawable disc=new android.graphics.drawable.GradientDrawable();
        disc.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        disc.setColor(0xa6283032);
        cover.setBackground(disc);
        cover.setClipToOutline(true);
        coverRotation=android.animation.ValueAnimator.ofFloat(0f,360f);
        coverRotation.addUpdateListener(animation->{
            coverAngle=(float)animation.getAnimatedValue();
            cover.invalidate();
        });
        coverRotation.setInterpolator(new android.view.animation.LinearInterpolator());
        coverRotation.setDuration(42000L);
        coverRotation.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        int coverSize=Math.min(host.dp(320),host.getResources().getDisplayMetrics().heightPixels*36/100);
        LinearLayout.LayoutParams coverSpace=new LinearLayout.LayoutParams(coverSize,coverSize);
        coverSpace.bottomMargin=host.dp(8);
        info.addView(cover,coverSpace);
        title=host.text("",25);title.setGravity(Gravity.CENTER);title.setSingleLine(true);title.setEllipsize(android.text.TextUtils.TruncateAt.END);info.addView(title);
        artist=host.text("",21);artist.setTextColor(MainActivity.SECONDARY);artist.setGravity(Gravity.CENTER);artist.setSingleLine(true);info.addView(artist);
        fitCover=()->{
            int availableHeight=info.getHeight()-info.getPaddingTop()-info.getPaddingBottom();
            Paint.FontMetricsInt titleFont=title.getPaint().getFontMetricsInt(),artistFont=artist.getPaint().getFontMetricsInt();
            int labels=titleFont.bottom-titleFont.top+title.getCompoundPaddingTop()+title.getCompoundPaddingBottom()
                    +artistFont.bottom-artistFont.top+artist.getCompoundPaddingTop()+artist.getCompoundPaddingBottom();
            // Portrait trades width for height: the cover may take most of the page instead of a side pane.
            // Landscape leaves a little air around the record so the column does not look packed.
            int heightLimit=narrow
                    ?(availableHeight-labels-coverSpace.bottomMargin)*68/100
                    :Math.max(0,(availableHeight-labels-coverSpace.bottomMargin)*82/100);
            int widthLimit=narrow?info.getWidth()*88/100:info.getWidth()*62/100;
            int cap=narrow?Math.min(host.dp(420),Math.max(coverSize,host.dp(320))):host.dp(340);
            int size=Math.min(cap,Math.min(widthLimit,heightLimit));
            if(size>0&&size!=coverSpace.width){
                coverSpace.width=coverSpace.height=size;
                cover.setLayoutParams(coverSpace);
            }
        };
        info.addOnLayoutChangeListener((view,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom)->fitCover.run());
        title.addOnLayoutChangeListener((view,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom)->fitCover.run());
        artist.addOnLayoutChangeListener((view,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom)->fitCover.run());
        GestureDetector swipe=new GestureDetector(host,new GestureDetector.SimpleOnGestureListener(){
            @Override public boolean onDown(MotionEvent e){return true;}
            @Override public boolean onFling(MotionEvent start,MotionEvent end,float vx,float vy){
                if(start!=null && Math.abs(end.getX()-start.getX())>host.dp(55) && Math.abs(vx)>Math.abs(vy)) {
                    change(vx<0?1:-1,false);return true;
                }
                return false;
            }
        });
        cover.setOnTouchListener((v,e)->swipe.onTouchEvent(e));
        info.setFocusable(false);title.setFocusable(false);artist.setFocusable(false);
        rightPane=new FrameLayout(host);
        tabColumn=new LinearLayout(host);
        tabColumn.setOrientation(LinearLayout.VERTICAL);
        tabColumn.setGravity(Gravity.CENTER_HORIZONTAL);
        tabRow=new LinearLayout(host);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setGravity(Gravity.CENTER);
        tabLyrics=tabLabel("歌词");
        tabQueue=tabLabel("播放列表");
        tabManage=tabLabel("管理");
        tabLyrics.setOnClickListener(v->setContentTab(0));
        tabQueue.setOnClickListener(v->setContentTab(1));
        tabManage.setOnClickListener(v->openLyricsManager());
        LinearLayout.LayoutParams tabSlot=new LinearLayout.LayoutParams(-2,-2);
        tabSlot.setMargins(host.dp(12),0,host.dp(12),0);
        tabRow.addView(tabLyrics,tabSlot);
        LinearLayout.LayoutParams queueSlot=new LinearLayout.LayoutParams(-2,-2);
        queueSlot.setMargins(host.dp(12),0,host.dp(12),0);
        tabRow.addView(tabQueue,queueSlot);
        LinearLayout.LayoutParams manageSlot=new LinearLayout.LayoutParams(-2,-2);
        manageSlot.setMargins(host.dp(12),0,host.dp(12),0);
        tabRow.addView(tabManage,manageSlot);
        tabColumn.addView(tabRow,new LinearLayout.LayoutParams(-1,host.dp(50)));
        tabColumn.addView(rightPane,new LinearLayout.LayoutParams(-1,0,1));
        emptyLabel=host.text("这首歌没有歌词",24);
        emptyLabel.setTextColor(MainActivity.SECONDARY);
        emptyLabel.setGravity(Gravity.CENTER);
        newLyricButton=host.button("新建歌词",this::openLyricsManager);
        newLyricButton.setTextSize(22);
        emptyPanel=new LinearLayout(host);
        emptyPanel.setOrientation(LinearLayout.VERTICAL);
        emptyPanel.setGravity(Gravity.CENTER);
        emptyPanel.addView(emptyLabel);
        LinearLayout.LayoutParams newLyricSpace=new LinearLayout.LayoutParams(host.dp(200),host.dp(52));
        newLyricSpace.topMargin=host.dp(16);
        emptyPanel.addView(newLyricButton,newLyricSpace);
        emptyPanel.setVisibility(View.GONE);
        paneSwap=host.iconButton("swap","交换封面与歌词位置",this::togglePanes);
        // Reachable by the remote: it sits between the two columns, so the D-pad can land on it.
        paneSwap.setFocusable(true);
        paneSwap.setId(View.generateViewId());
        paneSwapBar=new FrameLayout(host);
        paneSwapBar.setFocusable(false);
        // A focused swap key lights up on the bar itself; the bar must not swallow focus first.
        paneSwapBar.setDescendantFocusability(android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS);
        paneSwapBar.addView(paneSwap,new FrameLayout.LayoutParams(host.dp(52),host.dp(52),Gravity.CENTER));
        panesSwapped=host.musicPanesSwapped();
        lyricsView=new LyricsPanel(host);
        lyricsView.setListener(new LyricsPanel.Listener(){
            @Override public void onTap(){}
            @Override public void onLineTap(int index){seekLyric(index);}
            @Override public void onUserScroll(){setFollowing(false);}
            @Override public void onScrollIdle(){
                ui.removeCallbacks(resumeFollow);
                ui.postDelayed(resumeFollow,FOLLOW_RESUME_DELAY);
            }
        });
        lyricSpace=new FrameLayout.LayoutParams(-1,-1);
        rightPane.addView(lyricsView,lyricSpace);
        lyricsView.setVisibility(View.GONE);
        queuePanel=new LinearLayout(host);
        queuePanel.setOrientation(LinearLayout.VERTICAL);
        queuePanel.setPadding(0,host.dp(4),0,0);
        queueView=new ListView(host);
        queueView.setFocusableInTouchMode(true);
        // Remote-friendly too: the swap key links straight into the visible list.
        queueView.setFocusable(true);
        queueView.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        queueView.setContentDescription("歌曲队列");
        host.styleListFocus(queueView,0x2268c9dd);
        queuePanel.addView(queueView,new LinearLayout.LayoutParams(-1,0,1));
        queueSpace=new FrameLayout.LayoutParams(-1,-1);
        queueSpace.setMargins(0,0,0,host.dp(6));
        rightPane.addView(queuePanel,queueSpace);
        queuePanel.setVisibility(View.GONE);
        rightPane.addView(emptyPanel,new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
        fitPane=()->{
            int height=body.getHeight();
            if(height<=0)return;
            // The tab strip already separates the lyrics from the top edge; only the bottom needs room.
            int dotsBand=narrow?Math.max(pagerDots.getHeight(),host.dp(28))+host.dp(10):host.dp(10);
            int topInset=host.dp(6);
            // While the transport bar floats over the page the text, and the page dots, must stop above it.
            int controlsRoom=narrow&&controlsShown&&bottomControls.getHeight()>0?bottomControls.getHeight():0;
            int bottomInset=narrow?Math.max(host.dp(12),controlsRoom+dotsBand):dotsBand;
            if(lyricSpace.topMargin!=topInset||lyricSpace.bottomMargin!=bottomInset){
                lyricSpace.topMargin=topInset;
                lyricSpace.bottomMargin=bottomInset;
                lyricsView.setLayoutParams(lyricSpace);
            }
            int queueTop=topInset, queueBottom=narrow?bottomInset:host.dp(14);
            if(queueSpace.topMargin!=queueTop||queueSpace.bottomMargin!=queueBottom){
                queueSpace.topMargin=queueTop;
                queueSpace.bottomMargin=queueBottom;
                queuePanel.setLayoutParams(queueSpace);
            }
            // In portrait the controls float over the album page, so the cover must stay above them.
            int infoBottom=narrow?(bottomControls.getHeight()>0?bottomControls.getHeight()+host.dp(8):host.dp(150)):0;
            int infoTop=host.dp(narrow?6:2);
            if(info.getPaddingTop()!=infoTop||info.getPaddingBottom()!=infoBottom){
                info.setPadding(0,infoTop,0,infoBottom);
                fitCover.run();
            }
            if(narrow&&pagerDots.getParent()!=null){
                FrameLayout.LayoutParams dotsSpace=(FrameLayout.LayoutParams)pagerDots.getLayoutParams();
                int dotsBottom=controlsShown?bottomControls.getHeight()+host.dp(6):host.dp(14);
                if(dotsSpace.bottomMargin!=dotsBottom){
                    dotsSpace.bottomMargin=dotsBottom;
                    pagerDots.setLayoutParams(dotsSpace);
                }
            }
        };
        body.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->fitPane.run());
        rightPane.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->fitPane.run());
        bottomControls.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->fitPane.run());
        time=host.text("",20);time.setSingleLine(true);time.setClickable(true);time.setFocusable(false);bottomControls.addView(time);
        progress=new SeekBar(host) {
            private final Paint cachePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected synchronized void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                if(cacheDuration<=0||cacheRanges.isEmpty())return;
                float left=getPaddingLeft(), width=getWidth()-left-getPaddingRight();
                float cursor=left+width*getProgress()/getMax();
                float thumbRadius=getThumb()==null?0:getThumb().getBounds().width()/2f;
                float center=(getHeight()+getPaddingTop()-getPaddingBottom())/2f;
                cachePaint.setColor(0xffaaaaaa);
                for(long[] range:cacheRanges){
                    float start=Math.max(cursor+thumbRadius,left+width*range[0]/cacheDuration);
                    float end=Math.min(left+width,left+width*range[1]/cacheDuration);
                    if(end>start)canvas.drawRect(start,center-host.dp(3),end,center+host.dp(3),cachePaint);
                }
            }
        };
        progress.setProgressDrawable(host.tvProgressTrack());
        progress.setId(View.generateViewId());
        progress.setMax(1000);
        progress.setKeyProgressIncrement(20);
        progress.setFocusableInTouchMode(true);
        progress.setClickable(true);
        progress.setPadding(host.dp(16),host.dp(6),host.dp(16),host.dp(6));
        android.graphics.drawable.StateListDrawable focus=new android.graphics.drawable.StateListDrawable();
        android.graphics.drawable.GradientDrawable border=new android.graphics.drawable.GradientDrawable();
        border.setCornerRadius(host.dp(8));
        border.setColor(0xff203136);
        border.setStroke(host.dp(3),0xff69e1f3);
        focus.addState(new int[]{android.R.attr.state_focused},border);
        focus.addState(new int[]{},new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        progress.setBackground(focus);
        progress.setThumbTintList(android.content.res.ColorStateList.valueOf(0xff69e1f3));
        progress.setContentDescription("音乐播放进度");
        bottomControls.addView(progress,new LinearLayout.LayoutParams(-1,host.dp(48)));
        progress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar bar){dragging=true;cancelAutoHide();}
            public void onStopTrackingTouch(SeekBar bar){dragging=false;seekProgress(bar.getProgress());scheduleHide();}
            public void onProgressChanged(SeekBar bar,int position,boolean user){if(user&&!dragging)seekProgress(position);}
        });
        controls=new LinearLayout(host);controls.setGravity(Gravity.CENTER);
        controls.setClickable(true);controls.setFocusable(false);
        bottomControls.addView(controls,new LinearLayout.LayoutParams(-1,-2));
        Button previous=host.iconButton("previous","上一首",()->change(-1,false));
        previousButton=previous;
        controls.addView(previous);
        play=host.iconButton("pause","暂停",this::toggle);controls.addView(play);
        stop=host.iconButton("stop","停止",this::stopPlayback);controls.addView(stop);
        Button next=host.iconButton("next","下一首",()->change(1,false));
        nextButton=next;
        controls.addView(next);
        Button volume=host.iconButton("volume","音量",host::showVolumeSlider);
        volume.setVisibility(View.GONE);
        controls.addView(volume);
        modes=host.iconButton("sequence","顺序播放",this::cycleMode);controls.addView(modes);
        applyModeIcon();
        follow=host.iconButton("target","回到当前句",()->{setFollowing(true);play.requestFocusFromTouch();});controls.addView(follow);
        follow.setVisibility(View.GONE);
        queueButton=host.iconButton("list","播放队列",this::toggleQueue);
        controls.addView(queueButton);
        for(Button button:new Button[]{previous,play,stop,next,modes,follow,queueButton}){
            button.setNextFocusUpId(progress.getId());
            LinearLayout.LayoutParams size=(LinearLayout.LayoutParams)button.getLayoutParams();
            size.setMargins(host.dp(4),0,host.dp(4),0);
        }
        pagerDots=new LinearLayout(host);
        pagerDots.setOrientation(LinearLayout.HORIZONTAL);pagerDots.setGravity(Gravity.CENTER);pagerDots.setFocusable(false);
        // The dots are a tap target as well as an indicator, so they get room around the 8dp dots.
        pagerDots.setPadding(host.dp(18),host.dp(12),host.dp(18),host.dp(12));
        pageDot0=dotView();pageDot1=dotView();
        pagerDots.addView(pageDot0,new LinearLayout.LayoutParams(host.dp(8),host.dp(8)));
        LinearLayout.LayoutParams secondDot=new LinearLayout.LayoutParams(host.dp(8),host.dp(8));
        secondDot.setMarginStart(host.dp(8));
        pagerDots.addView(pageDot1,secondDot);
        pagerDots.setVisibility(View.GONE);
        pagerDots.setOnClickListener(view -> switchPage(pagerPage==0?1:-1));
        progress.setNextFocusDownId(play.getId());
        volumeBar.setNextFocusLeftId(backButton.getId());
        backButton.setNextFocusRightId(volumeBar.getId());
        lyricsView.setId(View.generateViewId());
        // Focus is the only way in: the cursor appears on the line being sung, and leaving resumes following.
        lyricsView.setOnFocusChangeListener((view,hasFocus)->{
            if(hasFocus){
                setFollowing(false);
                lyricCursor=Math.max(0,activeLine);
                lyricsView.setCursor(lyricCursor);
            }else if(lyricCursor>=0){
                cancelLyricHold();
                setFollowing(true);
            }
        });
        queueView.setId(View.generateViewId());
        queueView.setNextFocusDownId(queueButton.getId());
        queueView.setAdapter(new BaseAdapter(){
            @Override public int getCount(){return songs.size();}
            @Override public Object getItem(int position){return songs.get(position);}
            @Override public long getItemId(int position){return position;}
            @Override public View getView(int position,View recycled,ViewGroup parent){
                TextView row=recycled instanceof TextView?(TextView)recycled:host.text("",22);
                MainActivity.Entry song=songs.get(position);
                String name=songTitles.getOrDefault(song.url,song.name);
                String artistName=songArtists.get(song.url);
                row.setText((position==MusicViewer.this.index?"▶  ":"")+name+(artistName==null?"":" · "+artistName));
                row.setTextColor(position==MusicViewer.this.index?0xff69e1f3:Color.WHITE);
                row.setSingleLine(true);
                row.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.setPadding(host.dp(12),host.dp(13),host.dp(12),host.dp(13));
                return row;
            }
        });
        queueView.setOnItemClickListener((list,view,position,id)->{
            closeQueue();
            if(position!=MusicViewer.this.index){MusicViewer.this.index=position;start();}
        });
        root.addView(chrome,new FrameLayout.LayoutParams(-1,-1));
        bufferingRate=host.text("",22);
        bufferingRate.setShadowLayer(host.dp(4),0,host.dp(1),Color.BLACK);
        bufferingRate.setVisibility(View.GONE);
        FrameLayout.LayoutParams rateSpot=new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.START);
        rateSpot.bottomMargin=host.dp(52);
        rateSpot.leftMargin=host.dp(24);
        root.addView(bufferingRate,rateSpot);
        screen.addView(root,new FrameLayout.LayoutParams(-1,-1));
        host.setContentView(screen);
        applyLayout();
        play.requestFocusFromTouch();
        bindPlayback();
        ui.post(tick);
    }

    private void bindPlayback(){
        if(closed||bound)return;
        stopped=false;
        stop.setEnabled(true);
        Intent service=new Intent(host,MusicPlaybackService.class);
        if(Build.VERSION.SDK_INT>=26)host.startForegroundService(service);else host.startService(service);
        bound=host.bindService(service,playbackConnection,android.content.Context.BIND_AUTO_CREATE);
    }

    private void stopPlayback(){
        MusicPlaybackService running=playback!=null?playback:MusicPlaybackService.current;
        if(running!=null)running.stopPlayback();
        else host.stopService(new Intent(host,MusicPlaybackService.class));
        if(!stopped)showStopped();
    }

    private void showStopped(){
        if(closed||stopped)return;
        stopped=true;paused=true;ended=false;generation++;
        if(job!=null)job.cancel(true);
        ui.removeCallbacks(tick);
        cancelAutoHide();
        player=null;server=null;dragging=false;
        root.setKeepScreenOn(false);
        updateCoverPlayback(false);clearBufferingRate();
        cacheDuration=0;cacheRanges=Collections.emptyList();progress.invalidate();
        progress.setProgress(0);progress.setEnabled(false);
        time.setText("00:00 / "+labelTime(lastDuration));
        lyricSeekTarget=-1;lyricTime=0;updateLyrics(0);
        host.updateIcon(play,"play","播放");
        stop.setEnabled(false);
        hideManagerForTrackChange();
        queueOpen=false;contentTab=0;setFollowing(true);syncLayout();
        if(playback!=null)playback.detach(playbackListener);
        playback=null;
        if(bound){host.unbindService(playbackConnection);bound=false;}
    }

    private void refreshCache(long position,long duration) {
        if(server==null)return;
        long now=SystemClock.elapsedRealtime();
        if(now-lastCacheRefresh<750)return;
        lastCacheRefresh=now;
        double rate=downloadRate.sample(server.streamedRemoteBytes(),now);
        if(bufferingSince!=0&&!paused&&now-bufferingSince>=900){
            bufferingRate.setText(DownloadRate.format(rate));
            bufferingRate.setVisibility(View.VISIBLE);
        }
        server.updatePlayback(position,duration);
        cacheDuration=duration;
        cacheRanges=server.bufferedRanges(duration);
        if(cacheRanges.isEmpty()){
            cacheRanges=server.estimatedAudioBuffer(duration);
        }
        progress.invalidate();
    }

    /** Android refuses a second parent, so a reparented view is released first. */
    private static void attach(ViewGroup parent,View child,int width,int height){
        ViewParent holder=child.getParent();
        if(holder instanceof ViewGroup)((ViewGroup)holder).removeView(child);
        parent.addView(child,new LinearLayout.LayoutParams(width,height));
    }

    private static void attach(ViewGroup parent,View child,ViewGroup.LayoutParams space){
        ViewParent holder=child.getParent();
        if(holder instanceof ViewGroup)((ViewGroup)holder).removeView(child);
        parent.addView(child,space);
    }

    /** Portrait pages the album column against the content column; landscape shows both side by side. */
    private void applyLayout(){
        narrow=host.narrowWindow();
        body.removeAllViews();
        page.removeAllViews();
        leftColumn.removeAllViews();
        rightPane.removeAllViews();
        LinearLayout.LayoutParams albumSpace=new LinearLayout.LayoutParams(0,-1,1);
        LinearLayout.LayoutParams contentSpace=new LinearLayout.LayoutParams(0,-1,1.35f);
        LinearLayout.LayoutParams swapSpace=new LinearLayout.LayoutParams(host.dp(60),-1);
        leftColumn.addView(volumeRow,new LinearLayout.LayoutParams(-1,host.dp(52)));
        leftColumn.addView(info,new LinearLayout.LayoutParams(-1,0,1));
        // The volume track sits on the back key's line, starting where that key ends: one header row.
        leftColumn.setPadding(0,0,0,0);
        volumeRow.setPadding(host.dp(60),0,host.dp(6),0);
        time.setTextSize(narrow?20:17);
        LinearLayout.LayoutParams progressSpace=(LinearLayout.LayoutParams)progress.getLayoutParams();
        if(progressSpace.height!=host.dp(narrow?48:40)){progressSpace.height=host.dp(narrow?48:40);progress.setLayoutParams(progressSpace);}
        rightPane.addView(lyricsView,lyricSpace);
        rightPane.addView(queuePanel,queueSpace);
        rightPane.addView(emptyPanel,new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
        if(narrow){
            // The controls ride over both pages, so they stay in the overlay instead of the album column.
            attach(chrome,bottomControls,new LinearLayout.LayoutParams(-1,-2));
            page.addView(leftColumn,new FrameLayout.LayoutParams(-1,-1));
            page.addView(tabColumn,new FrameLayout.LayoutParams(-1,-1));
            page.addView(pagerDots,new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL));
            body.setOrientation(LinearLayout.VERTICAL);
            body.setGravity(Gravity.TOP);
            body.addView(page,new LinearLayout.LayoutParams(-1,-1));
        }else{
            // The controls belong to the album column in landscape, not to the overlay.
            attach(leftColumn,bottomControls,new LinearLayout.LayoutParams(-1,-2));
            body.setOrientation(LinearLayout.HORIZONTAL);
            body.setGravity(Gravity.CENTER);
            // Wide screens keep the transport bar on screen: the album column is stable, nothing jumps.
            controlsShown=true;
            if(panesSwapped){
                body.addView(tabColumn,contentSpace);
                body.addView(paneSwapBar,swapSpace);
                body.addView(leftColumn,albumSpace);
            }else{
                body.addView(leftColumn,albumSpace);
                body.addView(paneSwapBar,swapSpace);
                body.addView(tabColumn,contentSpace);
            }
        }
        arrangeControls();
        syncLayout();
        body.requestLayout();
        rightPane.post(fitPane);
        leftColumn.post(fitPane);
    }

    /** The album column walks a fixed vertical chain; the swap key is a stop on it, and Left/Right reach the lyric side. */
    private void linkPaneFocus(){
        int swap=paneSwap.getId();
        View content=contentTab==1?queueView:(lyrics.isEmpty()?newLyricButton:lyricsView);
        // The tab strip is part of the remote walk as well: Up from the volume bar (or the back key) reaches it,
        // Left/Right walk the tabs and Down returns to whichever page the tab shows.
        tabLyrics.setNextFocusLeftId(tabLyrics.getId());
        tabLyrics.setNextFocusRightId(tabQueue.getId());
        tabQueue.setNextFocusLeftId(tabLyrics.getId());
        tabQueue.setNextFocusRightId(tabManage.getId());
        tabManage.setNextFocusLeftId(tabQueue.getId());
        tabManage.setNextFocusRightId(tabManage.getId());
        TextView activeTab=contentTab==1?tabQueue:tabLyrics;
        for(TextView tab:new TextView[]{tabLyrics,tabQueue,tabManage}){
            tab.setNextFocusUpId(volumeBar.getId());
            tab.setNextFocusDownId(content.getId());
        }
        volumeBar.setNextFocusUpId(activeTab.getId());
        backButton.setNextFocusDownId(activeTab.getId());
        if(narrow){
            // Portrait has no swap bar, so volume and progress stay direct vertical neighbours.
            volumeBar.setNextFocusDownId(progress.getId());
            progress.setNextFocusUpId(volumeBar.getId());
            return;
        }
        // Up/Down inside the album column: volume -> swap -> progress -> transport keys, and back up the same way.
        volumeBar.setNextFocusDownId(swap);
        paneSwap.setNextFocusUpId(volumeBar.getId());
        paneSwap.setNextFocusDownId(progress.getId());
        progress.setNextFocusUpId(swap);
        progress.setNextFocusDownId(play.getId());
        // Enter the lyric side with the horizontal key pointing towards it: lyrics on the right -> Right, on the left -> Left.
        if(panesSwapped){
            paneSwap.setNextFocusLeftId(content.getId());
            paneSwap.setNextFocusRightId(View.NO_ID);
            content.setNextFocusRightId(swap);
            content.setNextFocusLeftId(View.NO_ID);
        }else{
            paneSwap.setNextFocusRightId(content.getId());
            paneSwap.setNextFocusLeftId(View.NO_ID);
            content.setNextFocusLeftId(swap);
            content.setNextFocusRightId(View.NO_ID);
        }
    }

    /** Called by the host after a rotation or window resize; playback state is untouched. */
    void layoutMode(){
        applyLayout();
        if(managerOpen){
            // The lyric editor is on top; keep its focus instead of pulling it back to the play key.
            if(lyricsManager!=null)lyricsManager.refreshLayout();
            return;
        }
        // Rotation rebuilds the tree; keep the focus ring on the play key instead of the seek bar.
        play.requestFocus();
    }

    /** Six keys share the row; the follow key only appears while the lyrics are being browsed. */
    /** Six keys share one row; the follow key is gone because a stray row used to lift the transport bar. */
    private void arrangeControls(){
        Button[] primary={modes,previousButton,play,nextButton,stop,queueButton};
        controls.removeAllViews();
        for(Button button:primary){
            button.setNextFocusUpId(progress.getId());
            button.setNextFocusDownId(button.getId());
            LinearLayout.LayoutParams size=(LinearLayout.LayoutParams)button.getLayoutParams();
            // Six keys have to fit the column exactly: a wider row simply gets clipped by the edges.
            int margin=host.dp(narrow?2:1);
            size.setMargins(margin,0,margin,0);
            int keySize=host.dp(narrow?50:46);
            size.width=keySize;size.height=keySize;
            button.setLayoutParams(size);
            controls.addView(button);
        }
        follow.setVisibility(View.GONE);
    }

    private TextView tabLabel(String label){
        TextView tab=host.text(label,24);
        tab.setGravity(Gravity.CENTER);
        tab.setPadding(host.dp(6),host.dp(8),host.dp(6),host.dp(8));
        tab.setId(View.generateViewId());
        tab.setFocusable(true);
        tab.setClickable(true);
        android.graphics.drawable.StateListDrawable backgrounds=new android.graphics.drawable.StateListDrawable();
        backgrounds.addState(new int[]{android.R.attr.state_focused},host.buttonBackground(0xff24383e,MainActivity.ACCENT));
        backgrounds.addState(new int[]{},new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        tab.setBackground(backgrounds);
        return tab;
    }

    private void setContentTab(int tab){
        contentTab=tab;
        queueOpen=tab==1;
        if(queueOpen){
            exitAt=0;setFollowing(true);cancelAutoHide();
            ((BaseAdapter)queueView.getAdapter()).notifyDataSetChanged();
            queueView.setItemChecked(index,true);
            queueView.setSelection(index);
        }
        syncLayout();
        if(!queueOpen)setFollowing(true);
        if(!queueOpen)scheduleHide();
    }

    /** Volume changes can come from the hardware keys, so the track follows the system value. */
    private void syncVolumeBar(){
        int percent=VolumeControl.percent(host);
        if(volumeBar.getProgress()!=Math.round(percent/5f))volumeBar.setProgress(Math.round(percent/5f));
    }

    private View dotView(){
        View dot=new View(host);
        android.graphics.drawable.GradientDrawable shape=new android.graphics.drawable.GradientDrawable();
        shape.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        shape.setColor(0xff69e1f3);
        dot.setBackground(shape);
        return dot;
    }

    /** Rounded accent outline that appears only while the remote's cursor sits on this control. */
    private android.graphics.drawable.Drawable focusFrame(float radius){
        android.graphics.drawable.GradientDrawable border=new android.graphics.drawable.GradientDrawable();
        border.setCornerRadius(radius);
        border.setColor(0x33203136);
        border.setStroke(host.dp(2),MainActivity.ACCENT);
        android.graphics.drawable.StateListDrawable state=new android.graphics.drawable.StateListDrawable();
        state.addState(new int[]{android.R.attr.state_focused},border);
        state.addState(new int[]{},new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        return state;
    }

    private void updateDots(){
        pageDot0.setAlpha(pagerPage==0?1f:0.32f);
        pageDot1.setAlpha(pagerPage==1?1f:0.32f);
        tabLyrics.setTextColor(contentTab==0?MainActivity.ACCENT:MainActivity.SECONDARY);
        tabLyrics.setTypeface(contentTab==0?android.graphics.Typeface.DEFAULT_BOLD:android.graphics.Typeface.DEFAULT);
        tabQueue.setTextColor(contentTab==1?MainActivity.ACCENT:MainActivity.SECONDARY);
        tabQueue.setTypeface(contentTab==1?android.graphics.Typeface.DEFAULT_BOLD:android.graphics.Typeface.DEFAULT);
    }

    /** Slide to the other page; only the incoming page animates, nothing is measured twice. */
    private void switchPage(int delta){
        if(!narrow)return;
        int next=Math.max(0,Math.min(1,pagerPage+delta));
        if(next==pagerPage)return;
        pagerPage=next;
        syncLayout();
        View incoming=next==1?tabColumn:leftColumn;
        incoming.setTranslationX(delta>0?Math.max(1,page.getWidth()):-Math.max(1,page.getWidth()));
        incoming.animate().translationX(0f).setDuration(220).start();
        cancelAutoHide();
        scheduleHide();
    }

    /** Touch events arrive in root coordinates while views report screen coordinates, so both go to screen space. */
    private boolean inView(View view,float x,float y){
        int[] loc=new int[2],rootAt=new int[2];
        view.getLocationOnScreen(loc);
        root.getLocationOnScreen(rootAt);
        float sx=rootAt[0]+x,sy=rootAt[1]+y;
        return sx>=loc[0]&&sx<loc[0]+view.getWidth()&&sy>=loc[1]&&sy<loc[1]+view.getHeight();
    }

    /** True when the finger lands on a control that handles its own horizontal drags. */
    private boolean onControl(float x,float y){
        for(View view:new View[]{bottomControls,volumeBar,volumeRow,progress,pagerDots,tabRow}){
            if(view!=null&&view.getVisibility()==View.VISIBLE&&inView(view,x,y))return true;
        }
        return false;
    }

    private void togglePanes(){
        boolean fromKey=paneSwap.hasFocus();
        panesSwapped=!panesSwapped;
        host.musicPanesSwapped(panesSwapped);
        applyLayout();
        if(!narrow){
            // The columns slide into their new places instead of snapping.
            float shift=Math.max(1f,body.getWidth()/2f)*(panesSwapped?1f:-1f);
            for(View column:new View[]{leftColumn,tabColumn,paneSwapBar}){
                column.setTranslationX(shift);
                column.animate().translationX(0f).setDuration(260).start();
            }
            // Rebuilding the row drops focus; keep the remote's cursor on the key that was pressed.
            if(fromKey)paneSwap.post(paneSwap::requestFocus);
        }
        scheduleHide();
    }

    private void cycleMode(){
        mode=(mode+1)%4;
        host.musicLoopMode(mode);
        if(playback!=null)playback.mode(mode);
        applyModeIcon();
        scheduleHide();
    }

    private void applyModeIcon(){
        String[] labels={"顺序播放","单曲循环","列表循环","随机播放"};
        host.updateIcon(modes,new String[]{"sequence","repeatOne","repeat","shuffle"}[Math.floorMod(mode,4)],labels[Math.floorMod(mode,4)]);
    }
    /** The transport bar is always on screen, so there is nothing to schedule or cancel any more. */
    private void cancelAutoHide(){}

    /** Switching songs releases the old player before the new one exists; never trust the cached reference. */
    private MediaPlayer activePlayer(){
        MusicPlaybackService service=playback;
        if(service!=null){player=service.player();server=service.server();}
        MediaPlayer current=player;
        return current==null||current.isReleased()?null:current;
    }

    private void scheduleHide(){}

    private void syncLayout(){
        boolean chrome=controlsShown;
        top.setVisibility(chrome?View.VISIBLE:View.GONE);
        controls.setVisibility(chrome?View.VISIBLE:View.INVISIBLE);
        boolean progressVisible=true;
        time.setVisibility(progressVisible?View.VISIBLE:View.INVISIBLE);
        progress.setVisibility(progressVisible?View.VISIBLE:View.INVISIBLE);
        progress.setFocusable(chrome);
        lyricsView.setSeekEnabled(chrome);
        boolean hasLyrics=!lyrics.isEmpty();
        lyricsView.setVisibility(contentTab==0&&hasLyrics?View.VISIBLE:View.GONE);
        // The lyric panel takes focus like any other control now; entering it is what starts line browsing.
        lyricsView.setFocusable(contentTab==0&&hasLyrics);
        boolean emptyVisible=contentTab==0&&!hasLyrics;
        emptyPanel.setVisibility(emptyVisible?View.VISIBLE:View.GONE);
        newLyricButton.setFocusable(emptyVisible);
        queuePanel.setVisibility(contentTab==1?View.VISIBLE:View.GONE);
        if(narrow){
            // Both pages always exist; the second one simply says so when a song has no lyrics.
            leftColumn.setVisibility(pagerPage==0?View.VISIBLE:View.GONE);
            tabColumn.setVisibility(pagerPage==1?View.VISIBLE:View.GONE);
            // The dots only make sense over the lyric page; the queue list runs to the bottom edge.
            pagerDots.setVisibility(contentTab==1?View.GONE:View.VISIBLE);
        }else{
            leftColumn.setVisibility(View.VISIBLE);
            tabColumn.setVisibility(View.VISIBLE);
            pagerDots.setVisibility(View.GONE);
        }
        updateDots();
        linkPaneFocus();
        syncVolumeBar();
        rightPane.post(fitPane);
        leftColumn.post(fitPane);
    }

    private void toggleQueue(){
        if(queueOpen){closeQueue();return;}
        // Portrait keeps the queue on the second page, so the key carries the page over as well.
        if(narrow&&pagerPage!=1){queuePageJump=true;switchPage(1);}
        setContentTab(1);
        queueView.requestFocusFromTouch();
    }

    private void closeQueue(){
        queueOpen=false;
        contentTab=0;
        if(narrow&&queuePageJump){queuePageJump=false;switchPage(-1);}
        syncLayout();
        setFollowing(true);
        if(controlsShown)play.requestFocusFromTouch();
        scheduleHide();
    }

    void back(){
        if(queueOpen){closeQueue();return;}
        if(lyricCursor>=0){setFollowing(true);play.requestFocusFromTouch();return;}
        long now=SystemClock.elapsedRealtime();
        if(exitAt>0&&now-exitAt<=2400){host.closeMediaViewer();return;}
        exitAt=now;
        Toast.makeText(host,"再次按返回退出音乐播放",Toast.LENGTH_SHORT).show();
    }

    boolean key(KeyEvent event){
        int code=event.getKeyCode();
        boolean down=event.getAction()==KeyEvent.ACTION_DOWN;
        boolean confirm=code==KeyEvent.KEYCODE_DPAD_CENTER||code==KeyEvent.KEYCODE_ENTER||code==KeyEvent.KEYCODE_BUTTON_A;
        if(confirm||code>=KeyEvent.KEYCODE_DPAD_UP&&code<=KeyEvent.KEYCODE_DPAD_RIGHT){
            if(down)heldKeys.add(code);
            else if(event.getAction()==KeyEvent.ACTION_UP)heldKeys.remove(code);
            scheduleHide();
        }
        if(down&&code!=KeyEvent.KEYCODE_BACK)exitAt=0;
        boolean media=code==KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE||code==KeyEvent.KEYCODE_MEDIA_NEXT||code==KeyEvent.KEYCODE_MEDIA_PREVIOUS
                ||code==KeyEvent.KEYCODE_MEDIA_PLAY||code==KeyEvent.KEYCODE_MEDIA_PAUSE;
        if(media){
            if(down&&event.getRepeatCount()==0){
                if(code==KeyEvent.KEYCODE_MEDIA_PREVIOUS)change(-1,false);
                else if(code==KeyEvent.KEYCODE_MEDIA_NEXT)change(1,false);
                else if(code==KeyEvent.KEYCODE_MEDIA_PLAY)setPaused(false);
                else if(code==KeyEvent.KEYCODE_MEDIA_PAUSE)setPaused(true);
                else toggle();
            }
            return true;
        }
        // The lyric manager is a full-screen overlay with its own views; only Back belongs to the player.
        if(managerOpen){
            if(code==KeyEvent.KEYCODE_BACK){
                if(down&&event.getRepeatCount()==0&&lyricsManager!=null)lyricsManager.handleBack();
                return true;
            }
            if(code==KeyEvent.KEYCODE_MENU)return true;
            return false;
        }
        if(code==KeyEvent.KEYCODE_MENU){
            if(down&&event.getRepeatCount()==0)openLyricsManager();
            return true;
        }
        if(queueOpen)return false;
        // Android's SeekBar eats Up/Down to nudge the value; swallow them and walk the focus chain instead.
        View focused=host.getCurrentFocus();
        if((focused==volumeBar||focused==progress)&&(code==KeyEvent.KEYCODE_DPAD_UP||code==KeyEvent.KEYCODE_DPAD_DOWN)){
            if(down&&event.getRepeatCount()==0){
                View next=focused.focusSearch(code==KeyEvent.KEYCODE_DPAD_UP?View.FOCUS_UP:View.FOCUS_DOWN);
                if(next!=null&&next!=focused)next.requestFocus();
            }
            return true;
        }
        // With the cursor inside the lyric panel, Up/Down walk the lines and confirm seeks; Left/Right
        // stay free so the D-pad can still leave the panel.
        if(lyricCursor>=0){
            if(confirm){
                // Tap seeks to the line; holding confirm opens the lyric manager instead.
                if(down){
                    if(event.getRepeatCount()==0){
                        lyricHoldIndex=lyricCursor;
                        lyricHold=new Runnable(){
                            @Override public void run(){
                                if(lyricHold!=this)return;
                                lyricHold=null;
                                openLyricsManager();
                            }
                        };
                        ui.postDelayed(lyricHold,400);
                    }
                }else if(event.getAction()==KeyEvent.ACTION_UP&&lyricHold!=null){
                    ui.removeCallbacks(lyricHold);
                    lyricHold=null;
                    seekLyric(lyricHoldIndex);
                }
                return true;
            }
            if(code==KeyEvent.KEYCODE_DPAD_UP||code==KeyEvent.KEYCODE_DPAD_DOWN){
                if(down)browseLyric(code==KeyEvent.KEYCODE_DPAD_UP?-1:1);
                return true;
            }
        }
        return false;
    }

    private void browseLyric(int delta){
        lyricsView.moveCursor(delta);
        lyricCursor=lyricsView.cursor();
    }

    private void cancelLyricHold(){
        if(lyricHold!=null){ui.removeCallbacks(lyricHold);lyricHold=null;}
    }

    String currentUrl(){return songs.get(index).url;}

    // ------------------------------------------------------------------ lyric manager

    MainActivity activity(){return host;}
    MainActivity.Entry currentSong(){return songs.get(index);}
    String currentSongTitle(){
        MainActivity.Entry song=songs.get(index);
        String name=songTitles.get(song.url);
        return name!=null&&!name.isEmpty()?name:song.name;
    }
    long currentPosition(){
        MediaPlayer active=activePlayer();
        return active==null?0:Math.max(0,active.getTime());
    }
    List<Lyrics.Line> displayedLyrics(){return lyrics;}
    boolean displayedSynced(){return lyricsSynced;}
    MainActivity.Entry lyricsFile(){return lrcEntry;}
    boolean hasEmbeddedLyrics(){return embeddedLyrics!=null&&!embeddedLyrics.isEmpty();}
    jcifs.CIFSContext smbContext(){return playback==null?null:playback.smbContext();}
    void runStoreTask(Runnable task){
        worker.submit(()->{try{task.run();}catch(Throwable error){android.util.Log.w("SmbPlayer","lyrics store failed",error);}});
    }
    void postUi(Runnable task){ui.post(task);}

    void openLyricsManager(){
        if(closed||managerOpen)return;
        if(lyricsManager==null){
            lyricsManager=new LyricsManagerView(this);
            screen.addView(lyricsManager,new FrameLayout.LayoutParams(-1,-1));
        }
        managerFocusReturn=host.getCurrentFocus();
        managerOpen=true;
        lyricsManager.bringToFront();
        lyricsManager.open();
    }

    void closeLyricsManager(){
        if(!managerOpen)return;
        managerOpen=false;
        if(lyricsManager!=null)lyricsManager.setVisibility(View.GONE);
        setFollowing(true);
        View back=managerFocusReturn;managerFocusReturn=null;
        if(back!=null&&back.isAttachedToWindow()&&back.isShown()&&back.isEnabled())back.requestFocusFromTouch();
        else if(controlsShown)play.requestFocusFromTouch();
    }

    /** Hides the editor without touching focus when the queue moves on to another song. */
    private void hideManagerForTrackChange(){
        if(!managerOpen)return;
        managerOpen=false;
        managerFocusReturn=null;
        if(lyricsManager!=null)lyricsManager.setVisibility(View.GONE);
    }

    /** Keeps the visible sidecar list in step with a .lrc that was created, renamed or removed by the editor. */
    void registerSidecar(MainActivity.Entry entry){
        MainActivity.Entry previous=lrcEntry;
        if(previous!=null&&(entry==null||!previous.url.equals(entry.url))){
            for(int i=sidecars.size()-1;i>=0;i--)if(sidecars.get(i).url.equals(previous.url))sidecars.remove(i);
            if(playback!=null)playback.replaceSidecar(previous,null);
        }
        if(entry!=null){
            boolean known=false;
            for(MainActivity.Entry existing:sidecars)if(existing.url.equals(entry.url)){known=true;break;}
            if(!known){sidecars.add(entry);if(playback!=null)playback.replaceSidecar(null,entry);}
        }
        lrcEntry=entry;
    }

    /** Called after a save: both sources now carry the same text, so show it immediately. */
    void onLyricsSaved(List<Lyrics.Line> lines,MainActivity.Entry file){
        lyrics=lines;lyricsSynced=true;fileLyrics=lines;
        embeddedLyrics=lines.isEmpty()?null:new EmbeddedLyrics.Result(lines,true);
        lrcEntry=file;
        lyricCursor=-1;
        lyricsView.setLines(lines,true);
        syncLayout();
        lyricsView.setPlaybackPosition(Math.max(0,lyricTime));
        activeLine=lyricsView.activeLine();
        setFollowing(true);
    }

    void pause(){heldKeys.clear();touchActive=false;setPaused(true);}
    private void toggle(){setPaused(!paused);}
    private void setPaused(boolean value){
        if(stopped){if(!value)start();return;}
        paused=value;
        root.setKeepScreenOn(!paused);
        if(paused){updateCoverPlayback(false);clearBufferingRate();}
        host.updateIcon(play,paused?"play":"pause",paused?"播放":"暂停");
        if(playback!=null)playback.setPaused(value);
        if(paused)cancelAutoHide();else scheduleHide();
    }
    private void change(int delta,boolean ended){
        if(playback!=null)playback.change(delta,ended);
        else if(stopped){index=Math.floorMod(index+delta,songs.size());start();}
    }
    private void start(){
        if(playback!=null)playback.playAt(index);
        else bindPlayback();
    }

    private void loadTrack(){
        stopped=false;stop.setEnabled(true);
        lastDuration=0;
        ui.removeCallbacks(tick);ui.post(tick);
        cancelAutoHide();
        ended=false;
        int token=++generation;
        if(job!=null)job.cancel(true);
        // The song changed while editing: the draft belonged to the old track.
        if(managerOpen)hideManagerForTrackChange();
        player=playback.player();server=playback.server();
        downloadRate.reset();
        lastCacheRefresh=0;cacheDuration=0;
        cacheRanges=Collections.emptyList();
        progress.setProgress(0);
        progress.invalidate();
        MainActivity.Entry song=songs.get(index);
        title.setText(song.name);artist.setText("");
        coverAvailable=false;coverPlaying=false;
        coverRotation.cancel();coverAngle=0;
        int inset=host.dp(28);
        cover.setPadding(inset,inset,inset,inset);
        cover.setImageDrawable(new ActionIcon("music"));
        artworkBackground.setImageDrawable(null);
        time.setText("00:00 / —");progress.setEnabled(false);
        lyrics=Collections.emptyList();lyricsSynced=true;activeLine=-1;lyricTime=-1;lyricSeekTarget=-1;lyricCursor=-1;
        fileLyrics=Collections.emptyList();embeddedLyrics=null;lrcEntry=null;
        lyricsView.setLines(lyrics,false);lyricsView.setVisibility(View.GONE);setFollowing(true);
        paused=playback.paused();root.setKeepScreenOn(!paused);host.updateIcon(play,paused?"play":"pause",paused?"播放":"暂停");
        syncLayout();
        SmbPlaybackServer bridge=server;
        List<MainActivity.Entry> lyricFiles=new ArrayList<>(sidecars);
        // 0 reads the .lrc file first, 1 reads the embedded tag first; the other is the fallback.
        boolean tagFirst=host.lyricSource()==1;
        job=worker.submit(()->{
            // Both sources are read every time: the player needs one, the lyric manager needs to know about both.
            MainActivity.Entry fileEntry=findLyricsFile(song,lyricFiles);
            List<Lyrics.Line> fromFile=fileEntry==null?Collections.emptyList():readLyricsFile(fileEntry);
            EmbeddedLyrics.Result embedded=readEmbeddedLyrics(song);
            List<Lyrics.Line> lines=Collections.emptyList();
            boolean synced=true;
            if(tagFirst){
                if(embedded!=null&&!embedded.isEmpty()){lines=embedded.lines;synced=embedded.synced;}
                if(lines.isEmpty())lines=fromFile;
            }else{
                if(!fromFile.isEmpty())lines=fromFile;
                else if(embedded!=null&&!embedded.isEmpty()){lines=embedded.lines;synced=embedded.synced;}
            }
            final List<Lyrics.Line> result=lines;
            final boolean timed=synced;
            final List<Lyrics.Line> fileResult=fromFile;
            final EmbeddedLyrics.Result embeddedResult=embedded;
            final MainActivity.Entry lrc=fileEntry;
            ui.post(()->{
                if(closed||token!=generation)return;
                fileLyrics=fileResult;embeddedLyrics=embeddedResult;lrcEntry=lrc;
                lyrics=result;lyricsSynced=timed;lyricCursor=-1;activeLine=-1;
                lyricsView.setLines(result,timed);
                syncLayout();
                ui.post(()->{
                    if(closed||token!=generation)return;
                    // The panel owns the highlight; pull the playback position in once the lines exist.
                    lyricsView.setPlaybackPosition(Math.max(0,lyricTime));
                    activeLine=lyricsView.activeLine();
                });
            });
            readMetadata(song,bridge,token);
        });
        updateCoverPlayback(!paused);
        scheduleHide();
    }

    private MainActivity.Entry findLyricsFile(MainActivity.Entry song,List<MainActivity.Entry> files){
        int dot=song.name.lastIndexOf('.');
        String stem=dot>0?song.name.substring(0,dot):song.name;
        for(MainActivity.Entry entry:files)if(entry.name.equalsIgnoreCase(stem+".lrc"))return entry;
        return null;
    }

    private List<Lyrics.Line> readLyricsFile(MainActivity.Entry entry){
        try(InputStream in=playback.openAuxiliary(entry);ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] bytes=new byte[8192];int n;
            while((n=in.read(bytes))!=-1){if(out.size()+n>1024*1024)return Collections.emptyList();out.write(bytes,0,n);}
            return Lyrics.parse(out.toByteArray());
        }catch(IOException|RuntimeException ignored){return Collections.emptyList();}
    }

    private EmbeddedLyrics.Result readEmbeddedLyrics(MainActivity.Entry song){
        try(InputStream in=playback.openAuxiliary(song)){
            return EmbeddedLyrics.read(in);
        }catch(IOException|RuntimeException ignored){
            return null;
        }
    }

    private void readMetadata(MainActivity.Entry song,SmbPlaybackServer bridge,int token){
        MediaMetadataRetriever retriever=new MediaMetadataRetriever();
        try{
            if(bridge==null)retriever.setDataSource(host,Uri.parse(song.url));
            else retriever.setDataSource(bridge.url(),Collections.emptyMap());
            String name=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            String author=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
            byte[] data=retriever.getEmbeddedPicture();
            Bitmap art=null;
            if(data!=null&&data.length<=8*1024*1024){
                BitmapFactory.Options options=new BitmapFactory.Options();options.inJustDecodeBounds=true;
                BitmapFactory.decodeByteArray(data,0,data.length,options);
                options.inJustDecodeBounds=false;options.inSampleSize=1;
                while(Math.max(options.outWidth,options.outHeight)/options.inSampleSize>800)options.inSampleSize*=2;
                art=BitmapFactory.decodeByteArray(data,0,data.length,options);
            }
            Bitmap bitmap=art;
            Bitmap backdrop=artworkBackdrop(bitmap);
            ui.post(()->{
                if(closed||token!=generation){
                    if(bitmap!=null)bitmap.recycle();
                    if(backdrop!=null)backdrop.recycle();
                    return;
                }
                if(playback!=null)playback.metadata(name,author);
                if(name!=null&&!name.isEmpty()){songTitles.put(song.url,name);title.setText(name);}
                if(author!=null&&!author.isEmpty()){songArtists.put(song.url,author);artist.setText(author);}
                if(bitmap!=null){
                    cover.setPadding(0,0,0,0);
                    cover.setImageBitmap(bitmap);
                    coverAvailable=true;
                    updateCoverPlayback(coverPlaying);
                }
                if(backdrop!=null)artworkBackground.setImageBitmap(backdrop);
            });
        }catch(Exception|OutOfMemoryError ignored){}finally{try{retriever.release();}catch(Exception ignored){}}
    }

    private void updateCoverPlayback(boolean playing){
        coverPlaying=playing;
        if(coverAvailable&&playing){
            if(coverRotation.isPaused())coverRotation.resume();
            else if(!coverRotation.isStarted())coverRotation.start();
        }else if(coverRotation.isStarted()&&!coverRotation.isPaused())coverRotation.pause();
    }

    private void clearBufferingRate(){
        bufferingSince=0;
        bufferingRate.setVisibility(View.GONE);
    }

    private static Bitmap artworkBackdrop(Bitmap cover){
        if(cover==null)return null;
        final int size=48, radius=14;
        try{
            Bitmap sampled=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);
            Canvas canvas=new Canvas(sampled);
            canvas.drawColor(0xff121212);
            // Match the center crop used by the background without processing a screen-sized bitmap.
            float scale=(float)size/Math.min(cover.getWidth(),cover.getHeight());
            float width=cover.getWidth()*scale,height=cover.getHeight()*scale;
            canvas.drawBitmap(cover,null,new RectF((size-width)/2,(size-height)/2,
                    (size+width)/2,(size+height)/2),new Paint(Paint.FILTER_BITMAP_FLAG));
            int[] pixels=new int[size*size],horizontal=new int[pixels.length],vertical=new int[pixels.length];
            sampled.getPixels(pixels,0,size,0,0,size,size);
            float[] weights=new float[2*radius+1];
            float total=0;
            for(int offset=-radius;offset<=radius;offset++){
                float weight=(float)Math.exp(-(offset*offset)/50.0);
                weights[offset+radius]=weight;
                total+=weight;
            }
            for(int i=0;i<weights.length;i++)weights[i]/=total;
            blurArtwork(pixels,horizontal,size,weights,true);
            blurArtwork(horizontal,vertical,size,weights,false);
            sampled.setPixels(vertical,0,size,0,0,size,size);
            return sampled;
        }catch(RuntimeException|OutOfMemoryError ignored){return null;}
    }

    private static void blurArtwork(int[] source,int[] result,int size,float[] weights,boolean horizontal){
        int radius=weights.length/2;
        for(int y=0;y<size;y++){
            for(int x=0;x<size;x++){
                float red=0,green=0,blue=0;
                for(int offset=-radius;offset<=radius;offset++){
                    int row=horizontal?y:Math.max(0,Math.min(size-1,y+offset));
                    int column=horizontal?Math.max(0,Math.min(size-1,x+offset)):x;
                    int color=source[row*size+column];
                    float weight=weights[offset+radius];
                    red+=Color.red(color)*weight;
                    green+=Color.green(color)*weight;
                    blue+=Color.blue(color)*weight;
                }
                result[y*size+x]=Color.rgb(Math.round(red),Math.round(green),Math.round(blue));
            }
        }
    }
    private void updateLyricClock(long reported){
        if(reported<0)return;
        if(lyricSeekTarget>=0){
            long elapsed=SystemClock.uptimeMillis()-lyricSeekStarted;
            if(elapsed<2500&&(reported<lyricSeekTarget-120||reported>lyricSeekTarget+elapsed+1000))return;
            lyricTime=elapsed<2500?Math.max(lyricSeekTarget,reported):reported;
            lyricSeekTarget=-1;
        }
        if(reported+3000<lyricTime)lyricTime=reported;else lyricTime=Math.max(lyricTime,reported);
        updateLyrics(lyricTime);
    }

    private void updateLyrics(long position){
        if(!lyricsSynced||lyrics.isEmpty())return;
        lyricsView.setPlaybackPosition(Math.max(0,position));
        int painted=lyricsView.activeLine();
        if(android.util.Log.isLoggable("SmbPlayerLyrics",android.util.Log.VERBOSE))
            android.util.Log.v("SmbPlayerLyrics","line="+painted+" time="+position);
        activeLine=painted;
        // Portrait has no room for a second key row; tapping the lyric tab resumes following there.
        follow.setVisibility(narrow||automatic||lyrics.isEmpty()||!lyricsSynced?View.GONE:View.VISIBLE);
    }

    private void setFollowing(boolean value){
        boolean resume=value&&!automatic;
        automatic=value;
        ui.removeCallbacks(resumeFollow);
        lyricsView.setFollowing(value);
        follow.setVisibility(narrow||value||lyrics.isEmpty()||!lyricsSynced?View.GONE:View.VISIBLE);
        if(value){
            lyricCursor=-1;
            lyricsView.setCursor(-1);
        }
        if(!value)cancelAutoHide();else scheduleHide();
    }

    private void seekLyric(int index){
        if(!lyricsSynced||index<0||index>=lyrics.size())return;
        seek(lyrics.get(index).millis);
        setFollowing(true);
        if(controlsShown)play.requestFocusFromTouch();
    }
    private void seekProgress(int value){MediaPlayer active=activePlayer();if(active!=null)seek(active.getLength()*value/1000);}
    private void seek(long value){
        MediaPlayer active=activePlayer();
        if(active==null||!active.isSeekable())return;
        long target=Math.max(0,value);
        lyricTime=lyricSeekTarget=target;
        lyricSeekStarted=SystemClock.uptimeMillis();
        if(playback!=null)playback.seek(target);
        updateLyrics(target);
    }
    private static String labelTime(long millis){
        if(millis<0)return "—";
        return String.format(Locale.ROOT,"%02d:%02d",millis/60000,millis/1000%60);
    }
    @Override public void close(){
        closed=true;generation++;cancelLyricHold();ui.removeCallbacksAndMessages(null);
        if(job!=null)job.cancel(true);
        worker.shutdownNow();coverRotation.cancel();root.setKeepScreenOn(false);
        if(playback!=null)playback.detach(playbackListener);
        if(bound){host.unbindService(playbackConnection);bound=false;}
        playback=null;player=null;server=null;
    }
}
