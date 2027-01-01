package com.fishtts.reader.trilingual;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.Html;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ReaderService extends Service {
    private static final String TAG="FishTTSReaderService";
    static final String PLAY="play", PREFETCH="prefetch", RETAIN="retain", PAUSE="pause", RESUME="resume", SEEK="seek", SPEED="speed", SET_PREFS="set_prefs", STOP="stop", QUERY="query", START_LOCAL_QUEUE="start_local_queue";
    private static final String CHANNEL="fishtts_playback";
    private static final String FISH_MODEL="s2.1-pro-free";
    private static final String VOICE_REFERENCE="5052ca88eb5149a7a120846a13c8172a";
    private static final String SYNTHESIS_PROFILE="spoken-neutral-v2";
    private static final String NARRATION_PROFILE="mixed-narration-v11";
    private static final long IDLE_SHUTDOWN_DELAY_MS=90000L;
    private static final Pattern ENGLISH_NUMBER=Pattern.compile("(?<![\\p{L}\\p{M}0-9])([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)?)(st|nd|rd|th)?",Pattern.CASE_INSENSITIVE);
    private static final String[] ENGLISH_ONES={"zero","one","two","three","four","five","six","seven","eight","nine","ten","eleven","twelve","thirteen","fourteen","fifteen","sixteen","seventeen","eighteen","nineteen"};
    private static final String[] ENGLISH_TENS={"","","twenty","thirty","forty","fifty","sixty","seventy","eighty","ninety"};
    private static final String[] ENGLISH_SCALES={"","thousand","million","billion","trillion","quadrillion"};
    private static final int NOTIFICATION=731;
    private static final int GENERATION_CONCURRENCY=4;
    // Keep a larger native speech runway so a slow on-device TTS pass does not
    // leave the reader waiting between Chinese/English tracks or sentences.
    private static final int PREFETCH_UNITS=40;
    private static final int RETAIN_RADIUS=40;
    private final ExecutorService generator=Executors.newFixedThreadPool(GENERATION_CONCURRENCY);
    private final ExecutorService playbackBookLoader=Executors.newSingleThreadExecutor();
    private final ExecutorService permanentAudioValidator=Executors.newSingleThreadExecutor();
    private final ExecutorService cacheMaintenanceExecutor=Executors.newSingleThreadExecutor();
    private final AtomicBoolean cacheMaintenanceStarted=new AtomicBoolean(false);
    private final CountDownLatch cacheMaintenanceReady=new CountDownLatch(1);
    // Offline models share one synthesis engine lock. Queue their work by playback
    // priority rather than occupying the network pool with threads waiting on it.
    private final ThreadPoolExecutor offlineGenerator=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new PriorityBlockingQueue<>());
    private final AtomicLong offlineSequence=new AtomicLong();
    private final Object cacheLock=new Object();
    private final Map<AudioKey,AudioJob> jobs=new HashMap<>();
    private final Map<AudioKey,File> readyFiles=new HashMap<>();
    private final Handler handler=new Handler(Looper.getMainLooper());
    private final Runnable idleShutdown=this::shutdownIfIdle;

    private void shutdownIfIdle(){
        if(player==null&&!playRequested&&!hasPendingJobs()){
            markBackgroundSession(false,false);
            releaseWakeLock();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }
    private MediaPlayer player;
    private File audioFile;
    private String book="", lang="", text="";
    private static final class PlaybackUnit {
        final String zh,en,de;
        PlaybackUnit(String zh,String en,String de){this.zh=zh;this.en=en;this.de=de;}
        String text(String language){return "zh".equals(language)?zh:"en".equals(language)?en:de;}
    }
    private List<PlaybackUnit> playbackUnits=java.util.Collections.emptyList();
    private List<String> playbackLanguages=new ArrayList<>();
    private final Map<String,Float> playbackSpeeds=new HashMap<>();
    private final Set<AudioKey> playbackRetries=new HashSet<>();
    private String playbackBookFile="";
    private String preloadedPlaybackBookFile="";
    private boolean backgroundQueueEnabled=false, backgroundQueueLoading=false;
    private Future<?> playbackBookLoadTask;
    private String playbackLoadBook="", playbackLoadFile="";
    private int playbackLoadToken=-1, playbackLoadExpectedUnits=-1;
    private File pendingPreparedAudio;
    private Throwable pendingAudioError;
    private int pendingAudioToken=-1;
    private boolean syncQueueIndexOnNextState=false;
    private String completedBookOnNextState="";
    private int pendingSeekPosition=0;
    private volatile String prefetchBook="";
    private volatile int prefetchCenter=-1;
    private int index=-1, prefetchTotal=0;
    private float speed=1f;
    private volatile int requestNo=0;
    private boolean paused=false, playRequested=false;
    private long lastProgressWrite=0;
    private Set<AudioKey> prefetchKeys=new HashSet<>();
    private Set<AudioKey> prefetchDoneKeys=new HashSet<>();
    private Set<AudioKey> prefetchFailures=new HashSet<>();
    private PowerManager.WakeLock wakeLock;
    private MediaSession mediaSession;
    private OfflineSpeech offlineSpeech;
    private AudioManager audioManager;
    private AudioAttributes playbackAudioAttributes;
    private AudioFocusRequest audioFocusRequest;
    private boolean hasAudioFocus=false, pausedByAudioFocus=false;
    private static final class PreparedAudioItem { final File file; final String language; final String sha256; PreparedAudioItem(File f,String l,String s){file=f;language=l;sha256=s;} }
    private List<PreparedAudioItem> localAudioItems=java.util.Collections.emptyList();
    private String localAudioQueueId="",localAudioQueueTitle="";
    private int localAudioIndex=0;

    private final Runnable ticker=new Runnable(){ @Override public void run(){
        if(player!=null && player.isPlaying()) { int pos=player.getCurrentPosition(); int dur=player.getDuration(); if(SystemClock.elapsedRealtime()-lastProgressWrite>=5000)persist(pos); emit("playing",pos,dur,null); handler.postDelayed(this,1000); }
    }};

    private static final class AudioKey {
        final String book, lang;
        final int index;
        AudioKey(String book,int index,String lang){this.book=book;this.index=index;this.lang=lang;}
        @Override public boolean equals(Object other){if(this==other)return true;if(!(other instanceof AudioKey))return false;AudioKey k=(AudioKey)other;return index==k.index&&book.equals(k.book)&&lang.equals(k.lang);}
        @Override public int hashCode(){return 31*(31*book.hashCode()+index)+lang.hashCode();}
    }

    private static final class AudioJob {
        final CompletableFuture<File> result=new CompletableFuture<>();
        volatile Future<?> task;
        volatile HttpURLConnection connection;
        volatile boolean cancelled;
    }

    private static final class OfflineTask extends FutureTask<Void> implements Comparable<OfflineTask> {
        volatile int priority;
        final long sequence;
        OfflineTask(Runnable work,int priority,long sequence){super(work,null);this.priority=priority;this.sequence=sequence;}
        @Override public int compareTo(OfflineTask other){int order=Integer.compare(priority,other.priority);return order!=0?order:Long.compare(sequence,other.sequence);}
    }

    private void configureBackgroundQueue(Intent intent, int token){
        backgroundQueueEnabled=false;
        playbackBookFile=intent.getStringExtra("bookFile");
        boolean hasPreloadedUnits=playbackBookFile!=null&&!playbackBookFile.isEmpty()
                &&playbackBookFile.equals(preloadedPlaybackBookFile)&&!playbackUnits.isEmpty();
        playbackRetries.clear();
        parsePlaybackPreferences(intent.getStringExtra("playbackPreferences"));
        if("__word__".equals(book)||playbackBookFile==null||playbackBookFile.isEmpty()||playbackLanguages.isEmpty()){
            backgroundQueueLoading=false;
            playbackLoadFile="";
            return;
        }
        int expected=intent.getIntExtra("totalUnits",-1);
        if(hasPreloadedUnits){
            backgroundQueueLoading=false;
            playbackLoadFile="";
            backgroundQueueEnabled=index>=0&&index<playbackUnits.size()&&(expected<0||expected==playbackUnits.size());
            return;
        }
        playbackUnits=java.util.Collections.emptyList();
        if(backgroundQueueLoading&&playbackBookFile.equals(playbackLoadFile)&&book.equals(playbackLoadBook)){
            playbackLoadToken=token;
            playbackLoadExpectedUnits=expected;
            return;
        }
        if(playbackBookLoadTask!=null)playbackBookLoadTask.cancel(true);
        backgroundQueueLoading=true;
        playbackLoadBook=book;
        playbackLoadFile=playbackBookFile;
        playbackLoadToken=token;
        playbackLoadExpectedUnits=expected;
        final String targetBook=book,targetFile=playbackBookFile;
        try{
            playbackBookLoadTask=playbackBookLoader.submit(()->{
                List<PlaybackUnit> parsed=null;Exception failure=null;
                try{parsed=readPlaybackUnits(targetFile);}catch(Exception error){failure=error;}
                final List<PlaybackUnit> result=parsed;final Exception parseError=failure;
                handler.post(()->finishPlaybackBookLoad(targetBook,targetFile,result,parseError));
            });
        }catch(Exception error){backgroundQueueLoading=false;playbackLoadFile="";Log.w(TAG,"Could not schedule playback book parsing",error);}
    }

    private void finishPlaybackBookLoad(String targetBook,String targetFile,List<PlaybackUnit> parsed,Exception error){
        if(!backgroundQueueLoading||!targetFile.equals(playbackLoadFile)||!targetBook.equals(playbackLoadBook)
                ||playbackLoadToken!=requestNo||!targetBook.equals(book)||!targetFile.equals(playbackBookFile))return;
        backgroundQueueLoading=false;
        playbackBookLoadTask=null;
        playbackLoadFile="";
        if(error==null&&parsed!=null){
            playbackUnits=parsed;
            preloadedPlaybackBookFile=targetFile;
            int expected=playbackLoadExpectedUnits;
            if(!playbackUnits.isEmpty()&&index>=0&&index<playbackUnits.size()&&(expected<0||expected==playbackUnits.size()))backgroundQueueEnabled=true;
            else Log.w(TAG,"Native playback queue disabled because parsed book units do not match the reader window: parsed="+playbackUnits.size()+", expected="+expected);
        }else{
            playbackUnits=java.util.Collections.emptyList();
            Log.w(TAG,"Could not prepare native background queue; using the reader callback",error);
        }
        if(backgroundQueueEnabled&&!paused)refreshNativePrefetchWindow(index);
        startPendingAudioIfReady(requestNo);
    }

    private void startPendingAudioIfReady(int token){
        if(pendingAudioToken!=token)return;
        File ready=pendingPreparedAudio;Throwable failure=pendingAudioError;
        pendingPreparedAudio=null;pendingAudioError=null;pendingAudioToken=-1;playRequested=false;
        if(failure!=null){if(backgroundQueueEnabled)retryOrSkipNativeTrack(errorText(failure));else fail(errorText(failure));return;}
        if(ready!=null)preparePlayer(ready,token);
    }

    private void discardPendingAudio(){
        if(isTemporaryAudio(pendingPreparedAudio))deleteFile(pendingPreparedAudio);
        pendingPreparedAudio=null;pendingAudioError=null;pendingAudioToken=-1;
    }

    private void parsePlaybackPreferences(String raw){
        playbackLanguages=new ArrayList<>();
        playbackSpeeds.clear();
        try{
            JSONObject preferences=new JSONObject(raw==null?"{}":raw);
            JSONArray languages=preferences.optJSONArray("languages");
            if(languages!=null)for(int i=0;i<languages.length();i++){
                String value=languages.optString(i,"");
                if(isLanguage(value)&&!playbackLanguages.contains(value))playbackLanguages.add(value);
            }
            JSONObject speeds=preferences.optJSONObject("speeds");
            if(speeds!=null)for(String value:new String[]{"zh","en","de"})playbackSpeeds.put(value,clamp((float)speeds.optDouble(value,1.0)));
        }catch(Exception ignored){}
        if(playbackLanguages.isEmpty()&&isLanguage(lang))playbackLanguages.add(lang);
    }

    private List<PlaybackUnit> readPlaybackUnits(String path)throws Exception{
        File root=new File(getFilesDir(),"books").getCanonicalFile();
        File source=new File(path).getCanonicalFile();
        if(!source.toPath().startsWith(root.toPath())||!source.isFile())throw new java.io.IOException("播放书籍路径不在应用私有书库内");
        List<PlaybackUnit> result=new ArrayList<>();
        StringBuilder block=null;
        try(BufferedReader reader=new BufferedReader(new InputStreamReader(new FileInputStream(source),StandardCharsets.UTF_8),64*1024)){
            String line;
            while((line=reader.readLine())!=null){
                if(Thread.currentThread().isInterrupted())throw new java.io.InterruptedIOException("书籍解析已取消");
                if(line.startsWith("[[FTTS:UNIT=")&&line.endsWith("]]"))block=new StringBuilder();
                if(block==null)continue;
                block.append(line).append('\n');
                if(line.contains("[[FTTS:END_UNIT]]")){
                    String value=block.toString();
                    String zh=markedUnitText(value,"ZH"),en=markedUnitText(value,"EN"),de=markedUnitText(value,"DE");
                    if(!zh.isEmpty()&&!en.isEmpty())result.add(new PlaybackUnit(zh,en,de));
                    block=null;
                }
            }
        }
        return result;
    }

    private String markedUnitText(String block,String tag){
        String marker="[[FTTS:"+tag+"]]";
        int start=block.indexOf(marker);
        if(start<0)return "";
        start+=marker.length();
        int end=block.indexOf("[[FTTS:",start);
        return block.substring(start,end<0?block.length():end).trim();
    }

    private void updatePlaybackPreferences(String raw){
        if(!backgroundQueueEnabled)return;
        parsePlaybackPreferences(raw);
        if(playbackLanguages.isEmpty())backgroundQueueEnabled=false;
    }

    @Override public void onCreate(){
        super.onCreate(); createChannel();
        offlineSpeech=new OfflineSpeech(this);
        PowerManager pm=(PowerManager)getSystemService(POWER_SERVICE);
        wakeLock=pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"FishTTS:Playback");
        audioManager=(AudioManager)getSystemService(AUDIO_SERVICE);
        playbackAudioAttributes=new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
        audioFocusRequest=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(playbackAudioAttributes)
                .setOnAudioFocusChangeListener(this::handleAudioFocusChange,handler)
                .setWillPauseWhenDucked(true)
                .build();
        mediaSession=new MediaSession(this,"FishTTS Playback");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS|MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(new MediaSession.Callback(){
            @Override public void onPlay(){resumePlayback();}
            @Override public void onPause(){pausePlayback();}
            @Override public void onStop(){stopPlayback(true);}
            @Override public void onSeekTo(long position){seek((int)Math.max(0,Math.min(Integer.MAX_VALUE,position)));}
        });
        File cache=audioCacheDir();if(!cache.exists())cache.mkdirs();
    }

    // Cache/model migration can delete several large files. Keep it off the
    // service's main-thread startup path so Android can promote playback to a
    // foreground service before its startup deadline expires.
    private void ensureCacheMaintenance(){
        if(!cacheMaintenanceStarted.compareAndSet(false,true))return;
        cacheMaintenanceExecutor.execute(()->{
            try{
                File cache=audioCacheDir();if(!cache.exists())cache.mkdirs();
                android.content.SharedPreferences prefs=getSharedPreferences("reader_state",MODE_PRIVATE);
                if(!"en-lexicon-v3".equals(prefs.getString("english_lexicon_version",""))){File lexicon=new File(getFilesDir(),"tts-models/"+BuildConfig.ENGLISH_TTS_ENGINE+"/en/lexicon-en-us.txt");deleteFile(lexicon);deleteFile(new File(lexicon.getAbsolutePath()+".ok"));prefs.edit().putString("english_lexicon_version","en-lexicon-v3").commit();}
                if(!NARRATION_PROFILE.equals(prefs.getString("narration_profile_version",""))){File[] old=cache.listFiles();if(old!=null)for(File file:old)if(file.getName().matches("[0-9a-f]{64}_\\d+_en_.*\\.(wav|mp3)(\\.part)?"))deleteFile(file);prefs.edit().putString("narration_profile_version",NARRATION_PROFILE).apply();}
                if(!SYNTHESIS_PROFILE.equals(prefs.getString("tts_profile_version",""))){File[] old=cache.listFiles();if(old!=null)for(File file:old)if(file.getName().endsWith(".mp3")||file.getName().endsWith(".part"))deleteFile(file);prefs.edit().putString("tts_profile_version",SYNTHESIS_PROFILE).commit();}
                if(!OfflineSpeech.PROFILE.equals(prefs.getString("offline_tts_profile",""))){deleteRecursively(new File(getFilesDir(),"tts-models"));File[] oldAudio=cache.listFiles();if(oldAudio!=null)for(File file:oldAudio){String name=file.getName();if(name.matches("[0-9a-f]{64}_\\d+_(zh|en)_v2\\.mp3")||name.matches("[0-9a-f]{64}_\\d+_(zh|en)_(kokoro|kitten)_offline_v\\d+\\.wav"))deleteFile(file);}prefs.edit().putString("offline_tts_profile",OfflineSpeech.PROFILE).commit();}
                File[] stale=cache.listFiles();if(stale!=null)for(File file:stale)if(file.getName().endsWith(".part")||file.getName().startsWith("word-"))deleteFile(file);
                File oldCache=new File(getCacheDir(),"tts");File[] obsolete=oldCache.listFiles();if(obsolete!=null)for(File file:obsolete)deleteFile(file);oldCache.delete();
            }catch(Exception error){Log.e(TAG,"Could not finish audio-cache maintenance; playback will continue",error);}
            finally{cacheMaintenanceReady.countDown();}
        });
    }

    private void awaitCacheMaintenance() throws java.io.IOException {
        try{if(!cacheMaintenanceReady.await(120,TimeUnit.SECONDS))throw new java.io.IOException("离线语音缓存准备超时，请重试当前句");}
        catch(InterruptedException error){Thread.currentThread().interrupt();throw new java.io.IOException("离线语音缓存准备已取消",error);}
    }

    @Override public int onStartCommand(Intent intent,int flags,int startId){
        if(intent==null){if(restoreLocalQueueSession(startId))return START_STICKY;ensureCacheMaintenance();startForeground(NOTIFICATION,notification("正在恢复朗读服务"));return restoreBackgroundSession(startId)?START_STICKY:START_NOT_STICKY;}
        String action=intent.getAction();
        if(PLAY.equals(action)){ensureCacheMaintenance();begin(intent);}
        else if(START_LOCAL_QUEUE.equals(action)){startForeground(NOTIFICATION,notification("正在准备离线播放队列"));beginLocalQueue(intent);}
        else if(PREFETCH.equals(action)){ensureCacheMaintenance();beginPrefetch(intent);}
        else if(SET_PREFS.equals(action)){updatePlaybackPreferences(intent.getStringExtra("playbackPreferences"));if(player==null&&!playRequested&&!hasPendingJobs())stopSelf(startId);}
        else if(RETAIN.equals(action)){retainAudioWindow(intent.getStringExtra("book"),intent.getIntExtra("center",-1));if(player==null&&!playRequested&&!hasPendingJobs())stopSelf(startId);}
        else if(PAUSE.equals(action))pausePlayback();
        else if(RESUME.equals(action))resumePlayback();
        else if(SEEK.equals(action))seek(intent.getIntExtra("position",0));
        else if(SPEED.equals(action))setSpeed(intent.getFloatExtra("speed",1f));
        // stop() can be the first command after Android has already torn down
        // an idle service. Some Android builds still deliver that start through
        // the foreground-service start path. Promote before handling it so the
        // five-second FGS deadline cannot crash the whole app.
        else if(STOP.equals(action)){startForeground(NOTIFICATION,notification("正在停止播放"));stopPlayback(true);}
        else if(QUERY.equals(action)){emit(player==null?"idle":paused?"paused":"playing",safePosition(),safeDuration(),null);if(player==null&&!hasCachedWork())stopSelf();else reportPrefetchProgress();}
        return START_STICKY;
    }

    private boolean restoreLocalQueueSession(int startId){
        android.content.SharedPreferences prefs=getSharedPreferences("reader_state",MODE_PRIVATE);
        if(!prefs.getBoolean("learning_audio_active",false))return false;
        Intent intent=new Intent(this,ReaderService.class).setAction(START_LOCAL_QUEUE)
                .putExtra("queueId",prefs.getString("learning_audio_queue_id",""))
                .putExtra("index",prefs.getInt("learning_audio_index",0))
                .putExtra("restorePaused",!prefs.getBoolean("learning_audio_should_play",true));
        try{startForeground(NOTIFICATION,notification("正在恢复本机离线学习音频"));beginLocalQueue(intent);return true;}
        catch(Exception error){Log.e(TAG,"Could not restore persistent learning audio queue",error);prefs.edit().putBoolean("learning_audio_active",false).apply();stopForeground(STOP_FOREGROUND_REMOVE);stopSelf(startId);return false;}
    }

    private boolean isLocalAudioQueue(){return localAudioItems!=null&&!localAudioItems.isEmpty()&&!localAudioQueueId.isEmpty();}

    private void beginLocalQueue(Intent intent){
        try{
            getSharedPreferences("reader_state",MODE_PRIVATE).edit().putBoolean("background_session_active",false).apply();
            String queueId=intent.getStringExtra("queueId");
            if(queueId==null||!queueId.matches("q-[0-9a-f]{28}"))throw new java.io.IOException("本机离线队列 ID 不正确");
            File root=new File(getFilesDir(),"learning-audio").getCanonicalFile();
            File manifest=new File(new File(new File(root,"queues"),queueId),"queue.json").getCanonicalFile();
            if(!manifest.toPath().startsWith(root.toPath())||!manifest.isFile())throw new java.io.IOException("本机离线队列清单不存在");
            JSONObject queue;try(InputStream input=new FileInputStream(manifest)){queue=new JSONObject(new String(readBytes(input),StandardCharsets.UTF_8));}
            JSONArray values=queue.optJSONArray("items");
            if(queue.optInt("schema_version")!=1||!queue.optBoolean("ready")||values==null||values.length()<1||values.length()>20000)throw new java.io.IOException("本机离线队列清单无效");
            ArrayList<PreparedAudioItem> parsed=new ArrayList<>();File audioRoot=new File(root,"audio").getCanonicalFile();
            for(int i=0;i<values.length();i++){
                JSONObject item=values.getJSONObject(i);String sha=item.optString("audio_sha256","");String language=item.optString("language","");long bytes=item.optLong("bytes",0);
                if(!sha.matches("[0-9a-f]{64}")||!("en".equals(language)||"zh".equals(language))||bytes<44||bytes>100L*1024*1024)throw new java.io.IOException("离线音频清单中的项目无效");
                File file=new File(audioRoot,sha+".wav").getCanonicalFile();
                if(!file.toPath().startsWith(audioRoot.toPath())||!file.isFile()||file.length()!=bytes||!looksLikeWav(file))throw new java.io.IOException("离线音频缺失或 WAV 无效："+sha.substring(0,12));
                parsed.add(new PreparedAudioItem(file,language,sha));
            }
            localAudioItems=parsed;localAudioQueueId=queueId;localAudioQueueTitle=queue.optString("title","离线学习队列");
            int saved=getSharedPreferences("reader_state",MODE_PRIVATE).getInt("learning_audio_index",0);
            int requested=intent.getIntExtra("index",-1);
            boolean sameQueue=queueId.equals(getSharedPreferences("reader_state",MODE_PRIVATE).getString("learning_audio_queue_id",""));
            localAudioIndex=requested>=0?requested:(sameQueue?saved:0);
            if(localAudioIndex>=parsed.size())localAudioIndex=0;
            pendingSeekPosition=sameQueue?getSharedPreferences("reader_state",MODE_PRIVATE).getInt("learning_audio_position",0):0;
            paused=intent.getBooleanExtra("restorePaused",false);
            parsePlaybackPreferences(getSharedPreferences("reader_state",MODE_PRIVATE).getString("playback_preferences","{}"));
            playLocalAudioAt(localAudioIndex);
        }catch(Exception error){Log.e(TAG,"Could not start persistent learning audio queue",error);localAudioItems=java.util.Collections.emptyList();localAudioQueueId="";getSharedPreferences("reader_state",MODE_PRIVATE).edit().putBoolean("learning_audio_active",false).apply();emit("error",0,0,"本机离线播放失败："+error.getMessage());stopForeground(STOP_FOREGROUND_REMOVE);maybeIdle();}
    }

    private void playLocalAudioAt(int targetIndex){
        if(!isLocalAudioQueue()||targetIndex<0||targetIndex>=localAudioItems.size())return;
        PreparedAudioItem item=localAudioItems.get(targetIndex);
        try{
            handler.removeCallbacks(idleShutdown);++requestNo;discardPendingAudio();releasePlayer();deletePlayingAudio();
            localAudioIndex=targetIndex;book="__prepared_audio__:"+localAudioQueueId;index=targetIndex;lang=item.language;text=item.sha256;playbackBookFile="";backgroundQueueEnabled=false;backgroundQueueLoading=false;pausedByAudioFocus=false;playRequested=true;
        speed=playbackSpeeds.containsKey(lang)?playbackSpeeds.get(lang):1f;getSharedPreferences("reader_state",MODE_PRIVATE).edit().putBoolean("background_session_active",false).putBoolean("learning_audio_active",true).putBoolean("learning_audio_should_play",!paused).putString("learning_audio_queue_id",localAudioQueueId).putInt("learning_audio_index",localAudioIndex).putFloat("learning_audio_speed",speed).apply();keepAwake();startForeground(NOTIFICATION,notification("离线连续播放 · "+(targetIndex+1)+" / "+localAudioItems.size()));emit("loading",0,0,null);
            preparePlayer(item.file,requestNo);
        }catch(Exception error){fail("离线音频播放失败："+error.getMessage());}
    }

    private boolean advanceLocalAudioQueue(int completedDuration){
        if(!isLocalAudioQueue())return false;
        int next=localAudioIndex+1;
        if(next>=localAudioItems.size()){
            localAudioIndex=0;getSharedPreferences("reader_state",MODE_PRIVATE).edit().putBoolean("learning_audio_active",false).putInt("learning_audio_index",0).apply();localAudioItems=java.util.Collections.emptyList();localAudioQueueId="";localAudioQueueTitle="";abandonPlaybackAudioFocus();emit("ended",completedDuration,completedDuration,null);maybeIdle();return true;
        }
        pendingSeekPosition=0;playLocalAudioAt(next);return true;
    }

    private String sha256File(File file)throws Exception{MessageDigest digest=MessageDigest.getInstance("SHA-256");try(InputStream input=new FileInputStream(file)){byte[] buffer=new byte[65536];int count;while((count=input.read(buffer))!=-1)digest.update(buffer,0,count);}StringBuilder out=new StringBuilder();for(byte value:digest.digest())out.append(String.format(Locale.ROOT,"%02x",value));return out.toString();}
    @Override public IBinder onBind(Intent intent){return null;}

    private boolean restoreBackgroundSession(int startId){
        android.content.SharedPreferences prefs=getSharedPreferences("reader_state",MODE_PRIVATE);
        if(!prefs.getBoolean("background_session_active",false)){
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return false;
        }
        String savedBook=prefs.getString("background_book","");
        String savedLang=prefs.getString("background_lang","");
        String savedFile=prefs.getString("background_book_file","");
        if(savedBook.isEmpty()||!isLanguage(savedLang)||savedFile.isEmpty()){
            markBackgroundSession(false,false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return false;
        }
        try{
            startForeground(NOTIFICATION,notification("正在恢复后台播放"));
            List<PlaybackUnit> savedUnits=readPlaybackUnits(savedFile);
            int savedIndex=prefs.getInt("last_index",-1);
            if(savedIndex<0||savedIndex>=savedUnits.size())throw new java.io.IOException("已保存的句子位置无效");
            String savedText=savedUnits.get(savedIndex).text(savedLang);
            if(!hasSpeakableText(savedText,savedLang)){
                while(++savedIndex<savedUnits.size()&&!hasSpeakableText(savedUnits.get(savedIndex).text(savedLang),savedLang)){}
                if(savedIndex>=savedUnits.size())throw new java.io.IOException("书籍已没有可朗读的后续内容");
                savedText=savedUnits.get(savedIndex).text(savedLang);
            }
            playbackUnits=savedUnits;
            preloadedPlaybackBookFile=savedFile;
            Intent resume=new Intent(this,ReaderService.class).setAction(PLAY)
                    .putExtra("book",savedBook).putExtra("index",savedIndex).putExtra("lang",savedLang)
                    .putExtra("text",savedText).putExtra("speed",prefs.getFloat("last_speed",1f))
                    .putExtra("position",prefs.getInt("last_position",0))
                    .putExtra("playbackPreferences",prefs.getString("playback_preferences","{}"))
                    .putExtra("bookFile",savedFile).putExtra("totalUnits",savedUnits.size())
                    .putExtra("restorePaused",!prefs.getBoolean("background_should_play",true));
            begin(resume);
            Log.i(TAG,"Restored background playback after service restart at unit "+(savedIndex+1));
            return true;
        }catch(Exception error){
            Log.e(TAG,"Could not restore the saved background playback session",error);
            markBackgroundSession(false,false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return false;
        }
    }

    private void markBackgroundSession(boolean active,boolean shouldPlay){
        if(isLocalAudioQueue()){
            getSharedPreferences("reader_state",MODE_PRIVATE).edit().putBoolean("background_session_active",false).putBoolean("learning_audio_active",active).putBoolean("learning_audio_should_play",active&&shouldPlay).putString("learning_audio_queue_id",localAudioQueueId).putInt("learning_audio_index",localAudioIndex).apply();
            return;
        }
        getSharedPreferences("reader_state",MODE_PRIVATE).edit()
                .putBoolean("background_session_active",active)
                .putBoolean("background_should_play",active&&shouldPlay)
                .apply();
    }

    private void begin(Intent intent){
        handler.removeCallbacks(idleShutdown);
        if(isLocalAudioQueue()){getSharedPreferences("reader_state",MODE_PRIVATE).edit().putBoolean("learning_audio_active",false).apply();localAudioItems=java.util.Collections.emptyList();localAudioQueueId="";localAudioQueueTitle="";}
        int token=++requestNo;
        discardPendingAudio();
        releasePlayer();deletePlayingAudio();
        book=intent.getStringExtra("book");index=intent.getIntExtra("index",-1);lang=intent.getStringExtra("lang");text=intent.getStringExtra("text");speed=clamp(intent.getFloatExtra("speed",1f));paused=intent.getBooleanExtra("restorePaused",false);
        startForeground(NOTIFICATION,notification("正在准备"+(isLanguage(lang)?langName():"")+"配音"));
        pendingSeekPosition=Math.max(0,intent.getIntExtra("position",0));
        if(text==null||text.trim().isEmpty()){fail("当前句子为空");return;}
        if(book==null||book.isEmpty()||lang==null||!isLanguage(lang)){fail("播放参数无效，请重新点击当前句子");return;}
        if(!hasSpeakableText(text,lang)){fail("EMPTY_AUDIO: 当前语段没有可朗读的"+langName()+"文字，已跳过");return;}
        configureBackgroundQueue(intent,token);
        playRequested=true;if(!"__word__".equals(book)){markBackgroundSession(true,!paused);persist(pendingSeekPosition);}
        keepAwake();emit("loading",0,0,null);
        AudioKey key=new AudioKey(book,index,lang);
        ensureAudio(key,text,true).whenComplete((file,error)->handler.post(()->{
            if(token!=requestNo){if(isTemporaryAudio(file))deleteFile(file);return;}
            if(error!=null){
                if(backgroundQueueLoading){pendingAudioToken=token;pendingAudioError=error;return;}
                playRequested=false;
                if(backgroundQueueEnabled)retryOrSkipNativeTrack(errorText(error));else fail(errorText(error));
                return;
            }
            synchronized(cacheLock){readyFiles.remove(key,file);if(prefetchKeys.contains(key))prefetchDoneKeys.add(key);}
            if(backgroundQueueLoading){pendingAudioToken=token;pendingPreparedAudio=file;return;}
            playRequested=false;preparePlayer(file,token);
        }));
        if(backgroundQueueEnabled&&!paused)refreshNativePrefetchWindow(index);
    }

    private void beginPrefetch(Intent intent){
        handler.removeCallbacks(idleShutdown);
        startForeground(NOTIFICATION,notification("正在并发生成后续配音")); keepAwake();
        String requestedBook=intent.getStringExtra("book"), raw=intent.getStringExtra("items");int center=intent.getIntExtra("center",-1);
        if(paused)return;
        if(requestedBook==null||requestedBook.isEmpty()||raw==null){reportPrefetchProgress();return;}
        LinkedHashMap<AudioKey,String> requested=new LinkedHashMap<>();
        try{
            JSONArray array=new JSONArray(raw);
            for(int i=0;i<array.length()&&i<250;i++){
                JSONObject row=array.optJSONObject(i);if(row==null)continue;
                int unit=row.optInt("index",-1);String voice=row.optString("lang","");
                if(unit<0||!isLanguage(voice))continue;
                String value=prepareNarrationText(row.optString("text",""),voice);
                if(!hasSpeakableText(value,voice))continue;
                AudioKey key=new AudioKey(requestedBook,unit,voice);requested.putIfAbsent(key,value);
            }
        }catch(Exception ignored){reportPrefetchProgress();return;}
        Set<AudioKey> wanted=new HashSet<>(requested.keySet());List<AudioJob> cancel=new ArrayList<>();
        synchronized(cacheLock){
            prefetchBook=requestedBook;prefetchCenter=center;prefetchKeys=wanted;prefetchDoneKeys=new HashSet<>();prefetchFailures=new HashSet<>();prefetchTotal=wanted.size();
            Iterator<Map.Entry<AudioKey,File>> ready=readyFiles.entrySet().iterator();
            while(ready.hasNext()){Map.Entry<AudioKey,File> item=ready.next();if(!insideWindow(item.getKey(),requestedBook,center)){ready.remove();}else if(item.getValue().isFile()&&wanted.contains(item.getKey()))prefetchDoneKeys.add(item.getKey());}
            Iterator<Map.Entry<AudioKey,AudioJob>> pending=jobs.entrySet().iterator();
            while(pending.hasNext()){Map.Entry<AudioKey,AudioJob> item=pending.next();if(!wanted.contains(item.getKey())){AudioJob job=item.getValue();job.cancelled=true;cancel.add(job);pending.remove();}}
        }
        for(AudioJob job:cancel)cancelJob(job);
        retainAudioWindow(requestedBook,center);
        for(Map.Entry<AudioKey,String> item:requested.entrySet())ensureAudio(item.getKey(),item.getValue(),false);
        reportPrefetchProgress();
    }

    private CompletableFuture<File> ensureAudio(AudioKey key,String value,boolean urgent){
        synchronized(cacheLock){
            if(!"__word__".equals(key.book)){
                File disk=audioFileFor(key);
                if(disk.isFile()&&looksLikeExpectedAudio(disk,key)){readyFiles.put(key,disk);if(prefetchKeys.contains(key))prefetchDoneKeys.add(key);return CompletableFuture.completedFuture(disk);}
                if(disk.exists())deleteFile(disk);
            }
            File cached=readyFiles.get(key);
            if(cached!=null&&cached.isFile())return CompletableFuture.completedFuture(cached);
            if(cached!=null)readyFiles.remove(key);
            AudioJob existing=jobs.get(key);if(existing!=null){
                if(urgent&&existing.task instanceof OfflineTask){OfflineTask queued=(OfflineTask)existing.task;if(offlineGenerator.getQueue().remove(queued)){queued.priority=0;offlineGenerator.execute(queued);}}
                return existing.result;
            }
            AudioJob job=new AudioJob();jobs.put(key,job);
            Runnable work=()->{
                File generated=null;
                try{
                    generated=requestAudio(job,key,value);
                    synchronized(cacheLock){if(job.cancelled){if(isTemporaryAudio(generated)||!insideWindow(key,prefetchBook,prefetchCenter))deleteFile(generated);throw new CancellationException("生成请求已取消");}if(!isTemporaryAudio(generated))readyFiles.put(key,generated);if(prefetchKeys.contains(key))prefetchDoneKeys.add(key);jobs.remove(key,job);}
                    job.result.complete(generated);reportPrefetchProgress();
                }catch(Exception error){
                    if(isTemporaryAudio(generated))deleteFile(generated);
                    synchronized(cacheLock){jobs.remove(key,job);if(prefetchKeys.contains(key))prefetchFailures.add(key);}
                    boolean stopWindow=isAuthOrLimitError(error);
                    if(stopWindow){reportPrefetchProgress();clearPrefetch();}
                    job.result.completeExceptionally(error);if(!stopWindow)reportPrefetchProgress();
                }
            };
            if(!"__word__".equals(key.book)&&("zh".equals(key.lang)||"en".equals(key.lang))){
                OfflineTask task=new OfflineTask(work,urgent?0:1,offlineSequence.getAndIncrement());job.task=task;offlineGenerator.execute(task);
            }else job.task=generator.submit(work);
            return job.result;
        }
    }

    private File requestOfflineAudio(AudioJob job,AudioKey key,String value)throws Exception{
        awaitCacheMaintenance();
        String narration=prepareNarrationText(value,key.lang);
        if(!hasSpeakableText(narration,key.lang))throw new Exception("EMPTY_AUDIO: 清除无效符号后没有可朗读正文");
        if(job.cancelled)throw new CancellationException("生成请求已取消");
        File dir=audioCacheDir();if(!dir.exists()&&!dir.mkdirs())throw new java.io.IOException("无法创建本地配音缓存目录");
        File target=audioFileFor(key),partial=new File(dir,target.getName()+".part");
        if(partial.exists())deleteFile(partial);
        try{
            offlineSpeech.synthesize(key.lang,narration,partial);
            if(job.cancelled||Thread.currentThread().isInterrupted())throw new CancellationException("生成请求已取消");
            if(!looksLikeWav(partial))throw new java.io.IOException("INVALID_AUDIO: 本地离线模型没有生成有效 WAV 音频");
            if(target.exists()&&!target.delete())throw new java.io.IOException("无法更新已有离线配音文件");
            if(!partial.renameTo(target))throw new java.io.IOException("无法保存生成的离线配音文件");
            Log.i(TAG,"Bundled offline synthesis completed: language="+key.lang+", bytes="+target.length());
            return target;
        }catch(Exception error){
            deleteFile(partial);
            if(error instanceof CancellationException)throw error;
            String detail=error.getMessage()==null?error.getClass().getSimpleName():error.getMessage();
            Log.e(TAG,"Offline synthesis failed: language="+key.lang+", unit="+(key.index+1)+", reason="+detail,error);
            throw new java.io.IOException("INVALID_AUDIO: 本地离线配音生成失败，正在重试当前句："+detail);
        }
    }
    private File requestAudio(AudioJob job,AudioKey key,String value)throws Exception{
        // Every Android English/Chinese request, including vocabulary and voice-test
        // requests using the synthetic __word__ book id, must stay on the bundled
        // offline models. Previously those short requests fell through to Fish Audio.
        if("zh".equals(key.lang)||"en".equals(key.lang))return requestOfflineAudio(job,key,value);
        String apiKey=SecretStore.load(this);
        if(apiKey.isEmpty())throw new Exception("Fish Audio API Key 未配置；请安装包含内置密钥的版本或配置本机密钥。");
        String narration=prepareNarrationText(value,key.lang);
        if(!hasSpeakableText(narration,key.lang))throw new Exception("EMPTY_AUDIO: 清除无效符号后没有可朗读正文");
        HttpURLConnection connection=null;File target=null,partial=null;boolean persistent=!"__word__".equals(key.book);
        try{
            if(job.cancelled)throw new CancellationException("生成请求已取消");
            URL endpoint=new URL("https://api.fish.audio/v1/tts");
            connection=(HttpURLConnection)endpoint.openConnection();job.connection=connection;
            connection.setRequestMethod("POST");connection.setConnectTimeout(20000);connection.setReadTimeout(90000);connection.setDoOutput(true);
            connection.setRequestProperty("Authorization","Bearer "+apiKey);connection.setRequestProperty("Content-Type","application/json");connection.setRequestProperty("model",FISH_MODEL);
            JSONObject payload=new JSONObject();payload.put("text","[spoken, neutral, not singing]\n"+narration);payload.put("format","mp3");payload.put("mp3_bitrate",128);payload.put("reference_id",VOICE_REFERENCE);
            payload.put("temperature",0.35);payload.put("top_p",0.7);payload.put("repetition_penalty",1.2);payload.put("normalize",true);
            payload.put("prosody",new JSONObject().put("speed",1.0).put("volume",0).put("normalize_loudness",true));
            try(OutputStream output=connection.getOutputStream()){output.write(payload.toString().getBytes(StandardCharsets.UTF_8));}
            int code=connection.getResponseCode();
            if(code<200||code>=300){InputStream error=connection.getErrorStream();String message=error==null?"":new String(readBytes(error),StandardCharsets.UTF_8);throw new Exception("Fish Audio HTTP "+code+(message.isEmpty()?"":": "+message));}
            if(job.cancelled)throw new CancellationException("生成请求已取消");
            File dir=audioCacheDir();if(!dir.exists()&&!dir.mkdirs())throw new java.io.IOException("无法创建本地配音缓存目录");
            target=persistent?audioFileFor(key):File.createTempFile("word-",".mp3",dir);
            partial=persistent?new File(dir,target.getName()+".part"):target;
            if(persistent&&partial.exists()&&!partial.delete())throw new java.io.IOException("无法清理上次未完成的配音文件");
            try(InputStream input=connection.getInputStream();FileOutputStream output=new FileOutputStream(partial)){
                byte[] buffer=new byte[32768];int count;
                while((count=input.read(buffer))!=-1){if(job.cancelled||Thread.currentThread().isInterrupted())throw new CancellationException("生成请求已取消");output.write(buffer,0,count);}
            }
            if(partial.length()==0)throw new java.io.IOException("EMPTY_AUDIO: Fish Audio 返回了空音频");
            if(!looksLikeMp3(partial))throw new java.io.IOException("INVALID_AUDIO: Fish Audio 返回内容不是有效 MP3，准备重试");
            if(persistent){if(target.exists()&&!target.delete())throw new java.io.IOException("无法更新已有配音文件");if(!partial.renameTo(target))throw new java.io.IOException("无法保存生成的配音文件");}
            return target;
        }catch(Exception error){if(persistent)deleteFile(partial);else deleteFile(target);throw error;}
        finally{if(connection!=null)connection.disconnect();job.connection=null;}
    }

    private void preparePlayer(File file,int token){
        if(isPermanentLearningAudio(file)){
            permanentAudioValidator.execute(()->{
                boolean valid=false;
                try{valid=file.isFile()&&looksLikeWav(file)&&file.length()>0&&sha256File(file).equals(file.getName().replaceFirst("\\.wav$",""));}catch(Exception ignored){}
                final boolean checked=valid;
                handler.post(()->{if(token!=requestNo)return;if(!checked){handlePlayerFailure("离线永久音频损坏或哈希不符；文件已保留，可通过 USB 再次校验补传");return;}preparePlayerInternal(file,token);});
            });
            return;
        }
        preparePlayerInternal(file,token);
    }

    private void preparePlayerInternal(File file,int token){
        if(token!=requestNo){if(isTemporaryAudio(file))deleteFile(file);return;}
        try{
            MediaPlayer mp=new MediaPlayer();player=mp;audioFile=file;
            mp.setAudioAttributes(playbackAudioAttributes);
            mp.setDataSource(file.getAbsolutePath());
            mp.setOnPreparedListener(p->{if(token!=requestNo){p.release();return;}try{if(pendingSeekPosition>0){p.seekTo(pendingSeekPosition);pendingSeekPosition=0;}p.setPlaybackParams(p.getPlaybackParams().setSpeed(speed));if(paused){updateNotification("已暂停");emit("paused",safePosition(),p.getDuration(),null);maybeIdle();return;}if(!requestPlaybackAudioFocus()){paused=true;pausedByAudioFocus=false;markBackgroundSession(true,false);persist(safePosition());updateNotification("系统音频被占用，点击继续");emit("paused",safePosition(),p.getDuration(),null);releaseWakeLock();return;}pausedByAudioFocus=false;p.start();updateNotification("正在播放"+langName());handler.removeCallbacks(ticker);handler.post(ticker);emit("playing",safePosition(),p.getDuration(),null);}catch(Exception error){handlePlayerFailure("播放失败："+error.getMessage());}});
            mp.setOnCompletionListener(p->{if(token==requestNo)handleTrackCompletion(p.getDuration());});
            mp.setOnErrorListener((p,what,extra)->{if(token==requestNo){releasePlayer();invalidatePlayingAudio();handlePlayerFailure("AUDIO_DECODE_ERROR: 音频解码失败 ("+what+","+extra+")");}return true;});
            mp.prepareAsync();
        }catch(Exception error){releasePlayer();invalidatePlayingAudio();handlePlayerFailure("AUDIO_DECODE_ERROR: 播放器初始化/解码失败："+error.getMessage());}
    }

    private void handleTrackCompletion(int duration){
        if(isLocalAudioQueue()){releasePlayer();deletePlayingAudio();advanceLocalAudioQueue(duration);return;}
        persist(0);playbackRetries.remove(new AudioKey(book,index,lang));releasePlayer();deletePlayingAudio();
        if(backgroundQueueEnabled&&(advanceBackgroundQueue()||advanceBackgroundBook()))return;
        backgroundQueueEnabled=false;markBackgroundSession(false,false);abandonPlaybackAudioFocus();emit("ended",duration,duration,null);maybeIdle();
    }

    private boolean advanceBackgroundQueue(){
        if(!backgroundQueueEnabled||playbackLanguages.isEmpty())return false;
        int currentLanguage=playbackLanguages.indexOf(lang);
        int firstIndex=currentLanguage>=0?index:index+1;
        for(int unitIndexCandidate=firstIndex;unitIndexCandidate<playbackUnits.size();unitIndexCandidate++){
            int firstLanguage=unitIndexCandidate==index&&currentLanguage>=0?currentLanguage+1:0;
            PlaybackUnit unit=playbackUnits.get(unitIndexCandidate);
            for(int languageIndex=firstLanguage;languageIndex<playbackLanguages.size();languageIndex++){
                String candidateLanguage=playbackLanguages.get(languageIndex);
                String candidateText=unit.text(candidateLanguage);
                if(!hasSpeakableText(candidateText,candidateLanguage))continue;
                index=unitIndexCandidate;lang=candidateLanguage;text=candidateText;
                speed=playbackSpeeds.containsKey(lang)?playbackSpeeds.get(lang):speed;
                persist(0);
                playRequested=true;
                keepAwake();
                handler.removeCallbacks(idleShutdown);
                startForeground(NOTIFICATION,notification("正在准备"+langName()+"配音"));
                syncQueueIndexOnNextState=true;emit("loading",0,0,null);
                requestNativeCurrentTrack();
                if(prefetchCenter<0||index>=prefetchCenter+PREFETCH_UNITS-3)refreshNativePrefetchWindow(index);
                return true;
            }
        }
        return false;
    }

    private boolean advanceBackgroundBook(){
        if(!backgroundQueueEnabled||playbackLanguages.isEmpty())return false;
        List<String> order=readPlaybackBookOrder();int current=order.indexOf(book);if(current<0)return false;
        android.content.SharedPreferences preferences=getSharedPreferences("reader_state",MODE_PRIVATE);
        for(int i=current+1;i<order.size();i++){
            String nextId=order.get(i);
            File nextFile=playbackFileForId(nextId);if(nextFile==null)continue;
            List<PlaybackUnit> nextUnits;
            try{nextUnits=readPlaybackUnits(nextFile.getAbsolutePath());}catch(Exception error){Log.w(TAG,"Skipping unreadable next book "+nextId,error);continue;}
            if(nextUnits.isEmpty())continue;
            String nextHash=hash(nextId);String[] nextLangs={"zh","en","de"};
            int nextIndex=Math.max(0,preferences.getInt("p_"+nextHash+"_i",0));
            if(nextIndex>=nextUnits.size())nextIndex=0;
            int preferredLang=Math.max(0,Math.min(2,preferences.getInt("p_"+nextHash+"_l",0)));
            int nextLangIndex=-1;
            outer:for(int unit=nextIndex;unit<nextUnits.size();unit++){
                int first=unit==nextIndex?playbackLanguages.indexOf(nextLangs[preferredLang]):0;
                if(first<0)first=0;
                for(int voice=first;voice<playbackLanguages.size();voice++){
                    String candidate=playbackLanguages.get(voice);
                    if(hasSpeakableText(nextUnits.get(unit).text(candidate),candidate)){nextIndex=unit;nextLangIndex=voice;break outer;}
                }
            }
            if(nextLangIndex<0)continue;
            completedBookOnNextState=book;
            String completedHash=hash(book);String completedKey="completed_count_"+completedHash;
            if(!preferences.edit().putInt(completedKey,preferences.getInt(completedKey,0)+1)
                    .putInt("p_"+completedHash+"_i",0).putInt("p_"+completedHash+"_l",0).commit())
                Log.w(TAG,"Could not save completion count for "+book);
            clearPrefetch();playbackRetries.clear();playbackUnits=nextUnits;playbackBookFile=nextFile.getAbsolutePath();preloadedPlaybackBookFile=playbackBookFile;
            book=nextId;index=nextIndex;lang=playbackLanguages.get(nextLangIndex);text=playbackUnits.get(index).text(lang);
            speed=playbackSpeeds.containsKey(lang)?playbackSpeeds.get(lang):speed;paused=false;pausedByAudioFocus=false;pendingSeekPosition=0;
            playRequested=true;persist(0);markBackgroundSession(true,true);keepAwake();handler.removeCallbacks(idleShutdown);
            startForeground(NOTIFICATION,notification("正在继续下一本 · 准备"+langName()+"配音"));syncQueueIndexOnNextState=true;emit("loading",0,0,null);
            requestNativeCurrentTrack();refreshNativePrefetchWindow(index);
            Log.i(TAG,"Automatically continued with next book: "+nextId);
            return true;
        }
        return false;
    }

    private List<String> readPlaybackBookOrder(){
        File file=new File(getFilesDir(),"playback_book_order.json");if(!file.isFile())return java.util.Collections.emptyList();
        ArrayList<String> result=new ArrayList<>();HashSet<String> seen=new HashSet<>();
        try(InputStream input=new FileInputStream(file)){
            JSONArray values=new JSONArray(new String(readBytes(input),StandardCharsets.UTF_8));
            for(int i=0;i<values.length();i++){String id=values.optString(i,"");if(isSafePlaybackBookId(id)&&seen.add(id))result.add(id);}
        }catch(Exception error){Log.w(TAG,"Could not load playback book order",error);return java.util.Collections.emptyList();}
        return result;
    }

    private boolean isSafePlaybackBookId(String id){
        if(id==null||!(id.startsWith("output/")||id.startsWith(".usb-articles/"))||!id.toLowerCase(Locale.ROOT).endsWith(".txt")||id.indexOf('\\')>=0)return false;
        for(String part:id.split("/"))if(part.isEmpty()||part.equals(".")||part.equals(".."))return false;
        return true;
    }

    private File playbackFileForId(String id){
        if(!isSafePlaybackBookId(id))return null;
        try{
            File root=new File(getFilesDir(),"books").getCanonicalFile();String relative=id.startsWith("output/")?id.substring("output/".length()):id;File file;
            boolean embedded=false;if(id.startsWith("output/"))for(String part:relative.split("/"))if(part.getBytes(StandardCharsets.UTF_8).length>180){embedded=true;break;}
            if(embedded&&id.startsWith("output/")){String digest=hash(id);file=new File(new File(new File(root,".embedded"),digest.substring(0,2)),digest+".txt");}
            else file=new File(root,id);
            file=file.getCanonicalFile();if(!file.toPath().startsWith(root.toPath())||!file.isFile()||!new File(file.getAbsolutePath()+".ok").isFile())return null;
            return file;
        }catch(Exception ignored){return null;}
    }

    private void requestNativeCurrentTrack(){
        AudioKey key=new AudioKey(book,index,lang);
        int token=++requestNo;
        playRequested=true;
        keepAwake();
        startForeground(NOTIFICATION,notification("正在准备"+langName()+"配音"));
        ensureAudio(key,text,true).whenComplete((file,error)->handler.post(()->{
            if(token!=requestNo)return;
            if(error!=null){
                if(isAuthOrLimitError(unwrapException(error))){backgroundQueueEnabled=false;fail(errorText(error));return;}
                retryOrSkipNativeTrack(errorText(error));
                return;
            }
            synchronized(cacheLock){readyFiles.remove(key,file);if(prefetchKeys.contains(key))prefetchDoneKeys.add(key);}
            playRequested=false;
            preparePlayer(file,token);
        }));
    }

    private Exception unwrapException(Throwable error){while(error.getCause()!=null)error=error.getCause();return error instanceof Exception?(Exception)error:new Exception(error);}

    private void retryOrSkipNativeTrack(String reason){
        AudioKey key=new AudioKey(book,index,lang);
        if(playbackRetries.add(key)){
            Log.w(TAG,"Retrying background track after synthesis/player failure: language="+lang+", unit="+(index+1)+", reason="+reason);
            requestNativeCurrentTrack();
            return;
        }
        playbackRetries.remove(key);
        Log.e(TAG,"Pausing at failed background track: language="+lang+", unit="+(index+1)+", reason="+reason);
        playRequested=false;
        paused=true;
        pausedByAudioFocus=false;
        markBackgroundSession(true,false);
        persist(0);
        releasePlayer();
        deletePlayingAudio();
        releaseWakeLock();
        updateNotification("第 "+(index+1)+" 句配音失败，点击继续重试");
        emit("error",0,0,reason);
    }

    private void handlePlayerFailure(String reason){
        if(backgroundQueueEnabled){retryOrSkipNativeTrack(reason);return;}
        fail(reason);
    }

    private void refreshNativePrefetchWindow(int center){
        if(!backgroundQueueEnabled||center<0||playbackLanguages.isEmpty())return;
        try{
            JSONArray items=new JSONArray();
            int end=Math.min(playbackUnits.size(),center+PREFETCH_UNITS);
            for(int unitIndexCandidate=center;unitIndexCandidate<end;unitIndexCandidate++){
                PlaybackUnit unit=playbackUnits.get(unitIndexCandidate);
                for(String language:playbackLanguages){
                    String value=prepareNarrationText(unit.text(language),language);
                    if(hasSpeakableText(value,language))items.put(new JSONObject().put("index",unitIndexCandidate).put("lang",language).put("text",value));
                }
            }
            Intent request=new Intent(this,ReaderService.class).setAction(PREFETCH)
                    .putExtra("book",book).putExtra("center",center).putExtra("items",items.toString());
            beginPrefetch(request);
        }catch(Exception error){Log.w(TAG,"Could not extend the native background audio queue",error);}
    }

    private void handleAudioFocusChange(int focusChange){
        if(focusChange==AudioManager.AUDIOFOCUS_GAIN){
            hasAudioFocus=true;
            if(pausedByAudioFocus){pausedByAudioFocus=false;resumePlayback();}
        }else if(focusChange==AudioManager.AUDIOFOCUS_LOSS_TRANSIENT||focusChange==AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK){
            hasAudioFocus=false;
            pausePlayback(true);
        }else if(focusChange==AudioManager.AUDIOFOCUS_LOSS){
            hasAudioFocus=false;
            pausedByAudioFocus=false;
            pausePlayback(false);
            abandonPlaybackAudioFocus();
        }
    }
    private boolean requestPlaybackAudioFocus(){
        if(audioManager==null||audioFocusRequest==null)return true;
        hasAudioFocus=audioManager.requestAudioFocus(audioFocusRequest)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return hasAudioFocus;
    }
    private void abandonPlaybackAudioFocus(){
        if(audioManager!=null&&audioFocusRequest!=null)audioManager.abandonAudioFocusRequest(audioFocusRequest);
        hasAudioFocus=false;
    }
    private void pausePlayback(){pausePlayback(false);}
    private void pausePlayback(boolean resumeWhenFocusReturns){
        if(player!=null&&player.isPlaying()){try{int position=player.getCurrentPosition();player.pause();paused=true;pausedByAudioFocus=resumeWhenFocusReturns;markBackgroundSession(true,false);persist(position);updateNotification("已暂停");emit("paused",position,player.getDuration(),null);maybeIdle();}catch(Exception ignored){}}
        else if(player==null&&playRequested&&!paused){paused=true;pausedByAudioFocus=resumeWhenFocusReturns;markBackgroundSession(true,false);persist(0);updateNotification("配音生成中，已暂停");emit("paused",0,0,null);}
        else if(!resumeWhenFocusReturns)pausedByAudioFocus=false;
        handler.removeCallbacks(ticker);
        if(paused){cancelFuturePrefetch();maybeIdle();}
    }
    private void resumePlayback(){
        if(player!=null&&paused){try{if(!requestPlaybackAudioFocus()){updateNotification("系统音频被占用，点击继续重试");emit("paused",safePosition(),safeDuration(),null);return;}pausedByAudioFocus=false;keepAwake();player.start();paused=false;markBackgroundSession(true,true);persist(player.getCurrentPosition());player.setPlaybackParams(player.getPlaybackParams().setSpeed(speed));updateNotification("正在播放"+langName());emit("playing",player.getCurrentPosition(),player.getDuration(),null);handler.post(ticker);if(backgroundQueueEnabled)refreshNativePrefetchWindow(index);}catch(Exception error){handlePlayerFailure("继续播放失败："+error.getMessage());}}
        else if(player==null&&playRequested&&paused&&isLocalAudioQueue()){paused=false;pausedByAudioFocus=false;playLocalAudioAt(localAudioIndex);}
        else if(player==null&&playRequested&&paused){paused=false;pausedByAudioFocus=false;markBackgroundSession(true,true);keepAwake();updateNotification("正在准备"+langName()+"配音");emit("loading",0,0,null);if(backgroundQueueEnabled)refreshNativePrefetchWindow(index);}
        else if(player==null&&paused&&index>=0&&text!=null&&!text.isEmpty()){
            if(!requestPlaybackAudioFocus()){updateNotification("系统音频被占用，点击继续重试");emit("paused",0,0,null);return;}
            paused=false;pausedByAudioFocus=false;markBackgroundSession(true,true);keepAwake();requestNativeCurrentTrack();if(backgroundQueueEnabled)refreshNativePrefetchWindow(index);
        }
    }
    private void seek(int milliseconds){if(player!=null){try{int position=Math.max(0,Math.min(milliseconds,player.getDuration()));player.seekTo(position);persist(position);emit(paused?"paused":"playing",position,player.getDuration(),null);}catch(Exception ignored){}}}
    private void setSpeed(float value){speed=clamp(value);if(player!=null){try{player.setPlaybackParams(player.getPlaybackParams().setSpeed(speed));}catch(Exception ignored){}emit(paused?"paused":"playing",player.getCurrentPosition(),player.getDuration(),null);}}

    private void stopPlayback(boolean announce){
        handler.removeCallbacks(idleShutdown);
        ++requestNo;int position=player==null?0:safePosition();
        if(announce){persist(position);emit("stopped",position,player==null?0:safeDuration(),null);}
        markBackgroundSession(false,false);
        playRequested=false;paused=false;pausedByAudioFocus=false;backgroundQueueLoading=false;backgroundQueueEnabled=false;
        localAudioItems=java.util.Collections.emptyList();localAudioQueueId="";localAudioQueueTitle="";
        playbackLoadFile="";playbackLoadBook="";if(playbackBookLoadTask!=null)playbackBookLoadTask.cancel(true);discardPendingAudio();
        releasePlayer();deletePlayingAudio();clearPrefetch();abandonPlaybackAudioFocus();stopForeground(STOP_FOREGROUND_REMOVE);releaseWakeLock();stopSelf();
    }

    private void fail(String message){playRequested=false;markBackgroundSession(false,false);emit("error",0,0,message);releasePlayer();deletePlayingAudio();paused=false;pausedByAudioFocus=false;abandonPlaybackAudioFocus();maybeIdle();}

    private void cancelFuturePrefetch(){
        List<AudioJob> cancel=new ArrayList<>();
        synchronized(cacheLock){
            Iterator<Map.Entry<AudioKey,AudioJob>> pending=jobs.entrySet().iterator();
            while(pending.hasNext()){
                Map.Entry<AudioKey,AudioJob> item=pending.next();AudioKey key=item.getKey();
                boolean current=key.book.equals(book)&&key.index==index&&key.lang.equals(lang);
                if(prefetchKeys.contains(key)&&!current){AudioJob job=item.getValue();job.cancelled=true;cancel.add(job);pending.remove();}
            }
            prefetchBook="";prefetchCenter=-1;prefetchKeys.clear();prefetchDoneKeys.clear();prefetchFailures.clear();prefetchTotal=0;
        }
        for(AudioJob job:cancel)cancelJob(job);
    }

    private void clearPrefetch(){
        List<AudioJob> cancel=new ArrayList<>();
        synchronized(cacheLock){for(AudioJob job:jobs.values()){job.cancelled=true;cancel.add(job);}jobs.clear();readyFiles.clear();prefetchKeys.clear();prefetchDoneKeys.clear();prefetchFailures.clear();prefetchTotal=0;}
        for(AudioJob job:cancel)cancelJob(job);
    }
    private void cancelJob(AudioJob job){job.cancelled=true;HttpURLConnection connection=job.connection;if(connection!=null)connection.disconnect();Future<?> task=job.task;if(task!=null){task.cancel(true);if(task instanceof OfflineTask)offlineGenerator.remove((OfflineTask)task);}job.result.completeExceptionally(new CancellationException("生成请求已取消"));}
    private void releasePlayer(){handler.removeCallbacks(ticker);if(player!=null){try{player.stop();}catch(Exception ignored){}try{player.release();}catch(Exception ignored){}player=null;}}
    private void deletePlayingAudio(){File current=audioFile;audioFile=null;if(isTemporaryAudio(current))deleteFile(current);}
    private void invalidatePlayingAudio(){File current=audioFile;audioFile=null;if(isTemporaryAudio(current))deleteFile(current);}
    private boolean isPermanentLearningAudio(File file){
        if(file==null)return false;
        try{File audioRoot=new File(new File(getFilesDir(),"learning-audio"),"audio").getCanonicalFile();return file.getCanonicalFile().toPath().startsWith(audioRoot.toPath());}catch(Exception ignored){return false;}
    }
    private void deleteFile(File file){if(file!=null&&file.exists())try{file.delete();}catch(Exception ignored){}}
    private void deleteRecursively(File file){if(file==null||!file.exists())return;File[] children=file.listFiles();if(children!=null)for(File child:children)deleteRecursively(child);deleteFile(file);}
    private boolean looksLikeWav(File file){
        if(file==null||file.length()<44)return false;
        try(InputStream input=new java.io.FileInputStream(file)){byte[] h=new byte[12];if(input.read(h)!=12)return false;return h[0]=='R'&&h[1]=='I'&&h[2]=='F'&&h[3]=='F'&&h[8]=='W'&&h[9]=='A'&&h[10]=='V'&&h[11]=='E';}catch(Exception ignored){return false;}
    }
    private boolean looksLikeExpectedAudio(File file,AudioKey key){return file.getName().endsWith(".wav")?looksLikeWav(file):looksLikeMp3(file);}
    private boolean looksLikeMp3(File file){
        if(file==null||file.length()<512)return false;
        try(InputStream input=new java.io.FileInputStream(file)){byte[] header=new byte[64];int count=input.read(header);if(count<4)return false;if(count>=3&&header[0]=='I'&&header[1]=='D'&&header[2]=='3')return true;for(int i=0;i<count-1;i++)if((header[i]&0xff)==0xff&&(header[i+1]&0xe0)==0xe0)return true;return false;}catch(Exception ignored){return false;}
    }
    private String prepareNarrationText(String value,String language){
        String text=Normalizer.normalize(Html.fromHtml(value==null?"":value,Html.FROM_HTML_MODE_LEGACY).toString(),Normalizer.Form.NFKC);
        StringBuilder clean=new StringBuilder(text.length());boolean space=false,lastWord=false;
        for(int offset=0;offset<text.length();){int cp=text.codePointAt(offset);offset+=Character.charCount(cp);int type=Character.getType(cp);boolean mark=type==Character.NON_SPACING_MARK||type==Character.COMBINING_SPACING_MARK||type==Character.ENCLOSING_MARK;Character.UnicodeScript script=Character.UnicodeScript.of(cp);boolean word=Character.isDigit(cp)||(Character.isLetter(cp)&&(script==Character.UnicodeScript.LATIN||(("zh".equals(language)||"en".equals(language))&&script==Character.UnicodeScript.HAN)))||(mark&&lastWord);
            if(Character.isWhitespace(cp)||Character.isSpaceChar(cp)){space=clean.length()>0;lastWord=false;continue;}
            if(word){int last=clean.length()==0?-1:clean.codePointBefore(clean.length());boolean numericSeparator=Character.isDigit(cp)&&(last=='.'||last==',')&&clean.length()>1&&Character.isDigit(clean.codePointBefore(clean.length()-Character.charCount(last)));if(clean.length()>0&&!numericSeparator&&(space||isNarrationSentencePunctuation(last)))clean.append(' ');clean.appendCodePoint(cp);space=false;lastWord=!mark;continue;}
            if(isNarrationPunctuation(cp,language)){int last=clean.length()==0?-1:clean.codePointBefore(clean.length());if(space&&clean.length()>0&&!isNarrationClosingPunctuation(cp)&&!isNarrationPunctuation(last,language))clean.append(' ');clean.appendCodePoint(cp);space=false;lastWord=false;continue;}
            space=clean.length()>0;lastWord=false;
        }
        String result=clean.toString().trim().replaceAll("\\s+([,.!?;:，。！？；：、])","$1").replaceAll("([,.!?;:，。！？；：、])\\1+","$1").replaceAll("([—–-])\\1+","$1");
        if("en".equals(language)&&!result.isEmpty()){
            result=result.replace('’','\'');
            result=result.replaceAll("(?i)\\b(would|could|should|might|must)'ve\\b", "$1 have")
                    .replaceAll("(?i)\\b(that|there|who|what|where|when|how)'ll\\b", "$1 will");
            result=expandEnglishNumbers(result);
            if(!result.matches("(?s).*[.!?…][\\\"'”’)]*$"))result+=".";
        }
        return result;
    }
    private String expandEnglishNumbers(String text){
        Matcher matcher=ENGLISH_NUMBER.matcher(text);StringBuffer result=new StringBuffer();
        while(matcher.find()){String spoken=englishNumberWords(matcher.group(1));if(matcher.group(2)!=null)spoken=englishOrdinal(spoken);matcher.appendReplacement(result,Matcher.quoteReplacement(spoken));}
        matcher.appendTail(result);return result.toString();
    }
    private String englishNumberWords(String value){
        String number=value.replace(",","");int decimal=number.indexOf('.');
        if(decimal>=0){StringBuilder result=new StringBuilder(englishIntegerWords(number.substring(0,decimal))).append(" point");for(int i=decimal+1;i<number.length();i++)result.append(' ').append(ENGLISH_ONES[number.charAt(i)-'0']);return result.toString();}
        return englishIntegerWords(number);
    }
    private String englishIntegerWords(String digits){
        int first=0;while(first<digits.length()-1&&digits.charAt(first)=='0')first++;
        if(first>0){StringBuilder spoken=new StringBuilder();for(int i=0;i<digits.length();i++){if(spoken.length()>0)spoken.append(' ');spoken.append(ENGLISH_ONES[digits.charAt(i)-'0']);}return spoken.toString();}
        digits=digits.substring(first);if(digits.length()>18){StringBuilder spoken=new StringBuilder();for(int i=0;i<digits.length();i++){if(spoken.length()>0)spoken.append(' ');spoken.append(ENGLISH_ONES[digits.charAt(i)-'0']);}return spoken.toString();}
        StringBuilder result=new StringBuilder();int scale=0;
        while(!digits.isEmpty()){
            int start=Math.max(0,digits.length()-3),group=Integer.parseInt(digits.substring(start));digits=digits.substring(0,start);
            if(group>0){String words=englishUnderThousand(group);if(scale>0)words+=" "+ENGLISH_SCALES[scale];if(result.length()>0)result.insert(0,' ');result.insert(0,words);}
            scale++;
        }
        return result.length()==0?"zero":result.toString();
    }
    private String englishUnderThousand(int number){
        StringBuilder result=new StringBuilder();if(number>=100){result.append(ENGLISH_ONES[number/100]).append(" hundred");number%=100;if(number>0)result.append(' ');}
        if(number>=20){result.append(ENGLISH_TENS[number/10]);number%=10;if(number>0)result.append(' ').append(ENGLISH_ONES[number]);}
        else if(number>0)result.append(ENGLISH_ONES[number]);return result.toString();
    }
    private String englishOrdinal(String words){
        int space=words.lastIndexOf(' ');String last=words.substring(space+1),ordinal;
        switch(last){case "one":ordinal="first";break;case "two":ordinal="second";break;case "three":ordinal="third";break;case "five":ordinal="fifth";break;case "eight":ordinal="eighth";break;case "nine":ordinal="ninth";break;case "twelve":ordinal="twelfth";break;default:ordinal=last.endsWith("y")?last.substring(0,last.length()-1)+"ieth":last+"th";}
        return words.substring(0,space+1)+ordinal;
    }
    private boolean isNarrationPunctuation(int cp,String language){String safe=".,!?;:'\"-—–…“”‘’„";if("zh".equals(language))safe+="，。！？；：、";return safe.indexOf(cp)>=0;}
    private boolean isNarrationSentencePunctuation(int cp){return ".,!?;:，。！？；：、…".indexOf(cp)>=0;}
    private boolean isNarrationClosingPunctuation(int cp){return ".,!?;:，。！？；：、…)]}”’".indexOf(cp)>=0;}
    private File audioCacheDir(){return new File(getFilesDir(),"tts-audio");}
    private File audioFileFor(AudioKey key){String suffix=("zh".equals(key.lang)||"en".equals(key.lang))?"_"+BuildConfig.ENGLISH_TTS_ENGINE+"_offline_v2.wav":"_v2.mp3";return new File(audioCacheDir(),hash(key.book)+"_"+key.index+"_"+key.lang+suffix);}
    private boolean isTemporaryAudio(File file){return file!=null&&file.getName().startsWith("word-");}
    private boolean insideWindow(AudioKey key,String targetBook,int center){return center>=0&&targetBook!=null&&targetBook.equals(key.book)&&key.index>=Math.max(0,center-RETAIN_RADIUS)&&key.index<=center+RETAIN_RADIUS;}
    private void retainAudioWindow(String targetBook,int center){
        if(targetBook==null||targetBook.isEmpty()||center<0)return;
        prefetchBook=targetBook;prefetchCenter=center;
        File[] files=audioCacheDir().listFiles();if(files==null)return;String prefix=hash(targetBook)+"_";
        for(File file:files){
            String name=file.getName();if(name.startsWith("word-")){deleteFile(file);continue;}
            String audioName=name.endsWith(".part")?name.substring(0,name.length()-5):name;
            if(!audioName.endsWith(".mp3")&&!audioName.endsWith(".wav"))continue;
            if(!audioName.startsWith(prefix)){deleteFile(file);continue;}
            String rest=audioName.substring(prefix.length());int separator=rest.indexOf('_');
            try{int unit=Integer.parseInt(rest.substring(0,separator));if(unit<Math.max(0,center-RETAIN_RADIUS)||unit>center+RETAIN_RADIUS)deleteFile(file);}
            catch(Exception invalidName){deleteFile(file);}
        }
    }
    private boolean hasPendingJobs(){synchronized(cacheLock){return !jobs.isEmpty();}}
    private void maybeIdle(){
        boolean hasJobs;
        synchronized(cacheLock){hasJobs=!jobs.isEmpty();}
        if(paused&&!hasJobs)releaseWakeLock();
        if(player==null&&!playRequested&&!backgroundQueueLoading&&!hasJobs){
            releaseWakeLock();
            handler.removeCallbacks(idleShutdown);
            handler.postDelayed(idleShutdown,IDLE_SHUTDOWN_DELAY_MS);
        } else handler.removeCallbacks(idleShutdown);
    }
    private boolean hasCachedWork(){synchronized(cacheLock){return !jobs.isEmpty()||!readyFiles.isEmpty();}}
    private void keepAwake(){if(wakeLock!=null&&!wakeLock.isHeld())wakeLock.acquire();}
    private void releaseWakeLock(){if(wakeLock!=null&&wakeLock.isHeld())wakeLock.release();}
    private int completedPrefetchCountLocked(){int count=0;for(AudioKey key:prefetchDoneKeys)if(prefetchKeys.contains(key))count++;return count;}
    private void reportPrefetchProgress(){
        final String target;final int done,total,failed;
        synchronized(cacheLock){target=prefetchBook;if(target.isEmpty())return;done=completedPrefetchCountLocked();total=prefetchTotal;failed=prefetchFailures.size();}
        handler.post(()->{Intent intent=new Intent(MainActivity.ACTION_STATE).setPackage(getPackageName());intent.putExtra("state","prefetch");intent.putExtra("book",target);intent.putExtra("prefetchDone",done);intent.putExtra("prefetchTotal",total);intent.putExtra("prefetchFailed",failed);sendBroadcast(intent);maybeIdle();});
    }

    private int safePosition(){try{return player.getCurrentPosition();}catch(Exception error){return 0;}}
    private int safeDuration(){try{return player.getDuration();}catch(Exception error){return 0;}}
    private boolean isLanguage(String value){return "zh".equals(value)||"en".equals(value)||"de".equals(value);}
    private boolean hasSpeakableText(String value,String language){
        String text=prepareNarrationText(value,language);
        for(int offset=0;offset<text.length();){int cp=text.codePointAt(offset);offset+=Character.charCount(cp);if(Character.isDigit(cp))return true;Character.UnicodeScript script=Character.UnicodeScript.of(cp);if(Character.isLetter(cp)&&(script==Character.UnicodeScript.LATIN||(("zh".equals(language)||"en".equals(language))&&script==Character.UnicodeScript.HAN)))return true;}
        return false;
    }
    private boolean isAuthOrLimitError(Exception error){String message=error.getMessage();return message!=null&&(message.contains("Fish Audio HTTP 401")||message.contains("Fish Audio HTTP 403")||message.contains("Fish Audio HTTP 429"));}
    private float clamp(float value){return Math.max(0.5f,Math.min(3f,value));}
    private String langName(){return "zh".equals(lang)?"中文":"de".equals(lang)?"德语":"英语";}
    private String errorText(Throwable error){Throwable cause=error;while(cause.getCause()!=null)cause=cause.getCause();return cause.getMessage()==null?cause.toString():cause.getMessage();}
    private void persist(int position){
        if("__word__".equals(book)||book.isEmpty())return;
        if(isLocalAudioQueue()){
            lastProgressWrite=SystemClock.elapsedRealtime();getSharedPreferences("reader_state",MODE_PRIVATE).edit().putBoolean("learning_audio_active",true).putBoolean("learning_audio_should_play",!paused).putString("learning_audio_queue_id",localAudioQueueId).putInt("learning_audio_index",localAudioIndex).putInt("learning_audio_position",Math.max(0,position)).putFloat("learning_audio_speed",speed).apply();return;
        }
        lastProgressWrite=SystemClock.elapsedRealtime();String key=hash(book);getSharedPreferences("reader_state",MODE_PRIVATE).edit().putString("last_book",book).putInt("last_index",index).putInt("last_lang_index","zh".equals(lang)?0:"en".equals(lang)?1:2).putInt("last_position",Math.max(0,position)).putFloat("last_speed",speed).putInt("p_"+key+"_i",index).putInt("p_"+key+"_l","zh".equals(lang)?0:"en".equals(lang)?1:2).putString("background_book",book).putString("background_lang",lang).putString("background_book_file",playbackBookFile==null?"":playbackBookFile).putBoolean("background_session_active",true).putBoolean("background_should_play",!paused).apply();
    }
    private String hash(String value){try{byte[] bytes=java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));StringBuilder result=new StringBuilder();for(byte b:bytes)result.append(String.format(Locale.ROOT,"%02x",b));return result.toString();}catch(Exception error){return Integer.toHexString(value.hashCode());}}
    private void emit(String state,int position,int duration,String error){
        updateMediaSession(state,position,duration);
        Intent intent=new Intent(MainActivity.ACTION_STATE).setPackage(getPackageName());intent.putExtra("state",state);intent.putExtra("book",book);intent.putExtra("index",index);intent.putExtra("lang",lang);intent.putExtra("position",position);intent.putExtra("duration",duration);intent.putExtra("speed",speed);intent.putExtra("error",error);intent.putExtra("syncIndex",syncQueueIndexOnNextState);syncQueueIndexOnNextState=false;if(!completedBookOnNextState.isEmpty()){intent.putExtra("completedBook",completedBookOnNextState);completedBookOnNextState="";}sendBroadcast(intent);
    }
    private void updateMediaSession(String state,int position,int duration){
        if(mediaSession==null)return;
        String title=isLocalAudioQueue()?localAudioQueueTitle:(book==null||book.isEmpty()||"__word__".equals(book)?text:new File(book).getName());
        if(title==null||title.isEmpty())title="FishTTS 三语听书";
        title=title.replaceFirst("(?i)\\.txt$","");
        MediaMetadata metadata=new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE,title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST,langName()+(index>=0?" · 第 "+(index+1)+" 句":""))
                .putLong(MediaMetadata.METADATA_KEY_DURATION,Math.max(0,duration)).build();
        mediaSession.setMetadata(metadata);
        int playbackState;
        switch(state){
            case "playing": playbackState=PlaybackState.STATE_PLAYING;break;
            case "paused": playbackState=PlaybackState.STATE_PAUSED;break;
            case "loading": playbackState=PlaybackState.STATE_BUFFERING;break;
            case "stopped": playbackState=PlaybackState.STATE_STOPPED;break;
            case "ended": playbackState=PlaybackState.STATE_PAUSED;break;
            case "error": playbackState=PlaybackState.STATE_ERROR;break;
            default: playbackState=PlaybackState.STATE_NONE;
        }
        long actions=PlaybackState.ACTION_PLAY|PlaybackState.ACTION_PAUSE|PlaybackState.ACTION_PLAY_PAUSE|PlaybackState.ACTION_STOP|PlaybackState.ACTION_SEEK_TO;
        float rate="playing".equals(state)?speed:0f;
        mediaSession.setPlaybackState(new PlaybackState.Builder().setActions(actions).setState(playbackState,Math.max(0,position),rate,SystemClock.elapsedRealtime()).build());
        mediaSession.setActive(!"idle".equals(state)&&!"stopped".equals(state)&&!"ended".equals(state)&&!"error".equals(state));
    }
    private byte[] readBytes(InputStream input)throws java.io.IOException{ByteArrayOutputStream output=new ByteArrayOutputStream();byte[] buffer=new byte[16384];int count;while((count=input.read(buffer))!=-1)output.write(buffer,0,count);return output.toByteArray();}
    private void createChannel(){if(Build.VERSION.SDK_INT>=26){NotificationChannel channel=new NotificationChannel(CHANNEL,"FishTTS 播放",NotificationManager.IMPORTANCE_LOW);channel.setDescription("后台听书播放控制");((NotificationManager)getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(channel);}}
    private Notification notification(String status){
        Intent open=new Intent(this,MainActivity.class);PendingIntent content=PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        String action=paused?RESUME:PAUSE,title=paused?"继续":"暂停";Intent control=new Intent(this,ReaderService.class).setAction(action);PendingIntent toggle=Build.VERSION.SDK_INT>=26?PendingIntent.getForegroundService(this,action.hashCode(),control,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE):PendingIntent.getService(this,action.hashCode(),control,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,CHANNEL):new Notification.Builder(this);
        String display=isLocalAudioQueue()?localAudioQueueTitle:(book==null||book.isEmpty()||"__word__".equals(book)?"FishTTS 三语听书":new File(book).getName().replaceFirst("(?i)\\.txt$",""));
        builder.setSmallIcon(android.R.drawable.ic_media_play).setCategory(Notification.CATEGORY_TRANSPORT).setContentTitle(display).setContentText(status).setContentIntent(content).setOngoing(true).setOnlyAlertOnce(true).addAction(paused?android.R.drawable.ic_media_play:android.R.drawable.ic_media_pause,title,toggle).setVisibility(Notification.VISIBILITY_PUBLIC);
        if(mediaSession!=null)builder.setStyle(new Notification.MediaStyle().setMediaSession(mediaSession.getSessionToken()).setShowActionsInCompactView(0));
        return builder.build();
    }
    private void updateNotification(String value){((NotificationManager)getSystemService(NOTIFICATION_SERVICE)).notify(NOTIFICATION,notification(value));}
    @Override public void onDestroy(){++requestNo;handler.removeCallbacks(ticker);handler.removeCallbacks(idleShutdown);releasePlayer();deletePlayingAudio();clearPrefetch();generator.shutdownNow();offlineGenerator.shutdownNow();cacheMaintenanceExecutor.shutdownNow();permanentAudioValidator.shutdownNow();if(offlineSpeech!=null){OfflineSpeech speech=offlineSpeech;Thread releaseThread=new Thread(speech::release,"fishtts-model-release");releaseThread.setDaemon(true);releaseThread.start();}releaseWakeLock();abandonPlaybackAudioFocus();playbackBookLoader.shutdownNow();discardPendingAudio();if(mediaSession!=null){mediaSession.setActive(false);mediaSession.release();mediaSession=null;}super.onDestroy();}
}
