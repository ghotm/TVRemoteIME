package xllib;

import android.os.Environment;
import android.text.TextUtils;
import android.util.Log;

import com.xunlei.downloadlib.XLTaskHelper;
import com.xunlei.downloadlib.parameter.TorrentFileInfo;
import com.xunlei.downloadlib.parameter.TorrentInfo;
import com.xunlei.downloadlib.parameter.XLTaskInfo;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Created by kingt on 2018/2/2.
 */

public class DownloadTask {
    public interface DownloadTaskBaseDirGetter{
        public abstract File getBaseDir();
    }

    private final static String TAG = "DownloadTask";
    private static File defaultBaseDir = new File(Environment.getExternalStorageDirectory(), "xlplayer");
    private static DownloadTaskBaseDirGetter downloadTaskBaseDirGetter;
    public static void setBaseDirGetter(DownloadTaskBaseDirGetter baseDirGetter){
        DownloadTask.downloadTaskBaseDirGetter = baseDirGetter;
    }
    private File getBaseDir(){
        DownloadTaskBaseDirGetter baseDirGetter = DownloadTask.downloadTaskBaseDirGetter;
        if(baseDirGetter != null){
            return baseDirGetter.getBaseDir();
        }else {
            return defaultBaseDir;
        }
    }

    public DownloadTask(){

    }

    private String url;
    private String name;
    private long taskId;
    private String localSavePath;
    private boolean mIsLiveMedia;
    private boolean isNetworkDownloadTask;
    private boolean isLocalMedia;
    private TorrentInfo torrentInfo;
    private int[] torrentMediaIndexs = null;
    private int[] torrentUnmediaIndexs = null;
    private int currentPlayMediaIndex = 0;
    private List<PlayListItem> playList = new ArrayList<>();

    public boolean isLiveMedia(){
        return this.mIsLiveMedia;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        // #9：先停止旧任务但暂不删除旧目录，旧目录是否删除延后到新保存路径确定之后再判断。
        // 旧实现 setUrl→stopTask→deleteTask 会在「新旧保存目录相同」（同名换线路、重复下发同一地址）
        // 时把新任务刚切入/复用的缓存目录整目录误删（异步删除还可能晚于新任务落盘），
        // 表现为切集即删缓存。仅在目录不同时才清理旧目录，保持单任务语义。
        final long oldTaskId = this.taskId;
        final String oldSavePath = this.stopTaskInternal(false);

        this.url = url;
        this.playList.clear();
        this.mIsLiveMedia = FileUtils.isLiveMedia(this.url);
        this.isNetworkDownloadTask = !this.mIsLiveMedia && FileUtils.isNetworkDownloadTask(this.url);
        this.name = this.mIsLiveMedia ? FileUtils.getWebMediaFileName(this.url) :
                     this.isNetworkDownloadTask ? this.safeRemoteFileName(this.url) : FileUtils.getFileName(this.url);
        this.localSavePath = (new File(getBaseDir(), FileUtils.getFileNameWithoutExt(this.name)).toString()) + "/";
        this.isLocalMedia = !this.mIsLiveMedia && !this.isNetworkDownloadTask && FileUtils.isMediaFile(this.name);
        this.torrentInfo = null;
        this.torrentMediaIndexs = null;
        this.torrentUnmediaIndexs = null;
        this.currentPlayMediaIndex = 0;
        if(this.isLocalMedia){
            playList.add(new PlayListItem(this.name, 0, new File(this.getUrl()).length()));
        }else if(this.mIsLiveMedia || this.isNetworkDownloadTask){
            playList.add(new PlayListItem(this.name, 0, 0L));
        } else if (".torrent".equals(FileUtils.getFileExt(this.name))) {
            // #9：种子解析依赖迅雷 .so，未初始化时抛 UnsatisfiedLinkError（Error 非 Exception），
            // 捕获 Throwable 降级为「种子解析失败」（torrentInfo=null），不崩溃
            try {
                this.torrentInfo = XLTaskHelper.instance().getTorrentInfo(this.url);
            } catch (Throwable t) {
                Log.w(TAG, "getTorrentInfo failed (engine not ready?): " + this.url, t);
                this.torrentInfo = null;
            }
            this.initTorrentIndexs();
        }

        // 旧目录存在且与新目录不同才删除：相同目录意味着新任务复用同一缓存，删除会误伤（#9）
        if(oldSavePath != null && !oldSavePath.equals(this.localSavePath)){
            try {
                XLTaskHelper.instance().deleteTask(oldTaskId, oldSavePath);
            } catch (Throwable t) {
                Log.w(TAG, "删除旧下载目录失败: " + oldSavePath, t);
            }
        }
    }

    /**
     * 网络任务文件名（#9）：迅雷引擎未就绪时 getFileName 会抛 UnsatisfiedLinkError，
     * 捕获后降级为本地字符串解析文件名，保证 setUrl 流程继续。
     */
    private String safeRemoteFileName(String url){
        try {
            return XLTaskHelper.instance().getFileName(url);
        } catch (Throwable t) {
            Log.w(TAG, "getFileName failed (engine not ready?), fallback to local parse: " + url, t);
            return FileUtils.getFileName(url);
        }
    }

    private void initTorrentIndexs(){
        this.currentPlayMediaIndex = -1;
        if(this.torrentInfo != null  && this.torrentInfo.mSubFileInfo != null){
            ArrayList<Integer> mediaIndexs = new ArrayList<>();
            ArrayList<Integer> unmediaIndexs = new ArrayList<>();
            for (int i = 0; i < torrentInfo.mSubFileInfo.length; i++) {
                TorrentFileInfo torrentFileInfo = torrentInfo.mSubFileInfo[i];
                if(FileUtils.isMediaFile(torrentFileInfo.mFileName)){
                    mediaIndexs.add(torrentFileInfo.mFileIndex);
                    playList.add(new PlayListItem(
                            TextUtils.isEmpty(torrentFileInfo.mSubPath) ? torrentFileInfo.mFileName :
                                    torrentFileInfo.mSubPath + "/" + torrentFileInfo.mFileName,
                            torrentFileInfo.mFileIndex, torrentFileInfo.mFileSize));
                }else{
                    unmediaIndexs.add(torrentFileInfo.mFileIndex);
                }
            }
            this.torrentMediaIndexs = new int[mediaIndexs.size()];
            this.torrentUnmediaIndexs = new int[unmediaIndexs.size()];
            for(int i=0; i<mediaIndexs.size(); i++)this.torrentMediaIndexs[i] = mediaIndexs.get(i);
            for(int i=0; i<unmediaIndexs.size(); i++)this.torrentUnmediaIndexs[i] = unmediaIndexs.get(i);
            this.currentPlayMediaIndex = this.torrentMediaIndexs.length > 0 ? this.torrentMediaIndexs[0] : -1;
        }
    }

    private int[] getTorrentDeselectedIndexs(){
        int[] indexs = new int[this.torrentUnmediaIndexs.length + this.torrentMediaIndexs.length -1];
        int offset = 0;
        for(int idx : this.torrentMediaIndexs){
            if(idx != this.currentPlayMediaIndex) {
                indexs[offset++] = idx;
            }
        }
        for(int idx : this.torrentUnmediaIndexs){
            indexs[offset ++] = idx;
        }
        return indexs;
    }

    public List<PlayListItem> getPlayList(){
        return this.playList;
    }

    public String getPlayUrl(){
        if(this.isLocalMedia || this.mIsLiveMedia){
            return this.getUrl();
        }else if(this.taskId != 0L){
            if(this.isNetworkDownloadTask){
                return this.safeLocalUrl(this.localSavePath + this.name);
            }else if(this.torrentInfo != null && this.currentPlayMediaIndex != -1){
                for(PlayListItem item : getPlayList()){
                    if(item.getIndex() == this.currentPlayMediaIndex){
                        return this.safeLocalUrl(this.localSavePath + item.getName());
                    }
                }
            }
        }
        return null;
    }

    /**
     * 本地代理地址（#9）：迅雷引擎未就绪时 getLoclUrl 抛 UnsatisfiedLinkError，
     * 捕获后返回 null 降级（调用方按「暂无播放地址」处理，不崩溃）。
     */
    private String safeLocalUrl(String filePath){
        try {
            return XLTaskHelper.instance().getLoclUrl(filePath);
        } catch (Throwable t) {
            Log.w(TAG, "getLoclUrl failed (engine not ready?): " + filePath, t);
            return null;
        }
    }
    public boolean changePlayItem(int index){
        if(this.torrentInfo != null && index != this.currentPlayMediaIndex){
            this.currentPlayMediaIndex = index;
            if(this.taskId != 0L){
                // #9：种子内切换子集只停止任务、保留共享目录缓存。旧实现 stopTask()（含 deleteTask）
                // 会把整个种子目录（含新选中子文件已下载数据）删掉再重下，切集即清缓存。
                this.stopTaskInternal(false);
                return this.startTask();
            }
            return true;
        }
        return false;
    }
    public PlayListItem getCurrentPlayItem(){
        for(PlayListItem item : this.getPlayList()){
            if(item.getIndex() == this.currentPlayMediaIndex) return item;
        }
        return null;
    }


    public boolean startTask(){
        if(TextUtils.isEmpty(this.url) || this.taskId != 0L){
            return false;
        }

        if(this.isNetworkDownloadTask){
            if(this.url.toLowerCase().startsWith("magnet:?")){
                Log.e(TAG, "暂时不支持magnet链的下载播放");
                return false;
            }else {
                // #9：addThunderTask（thunder/ftp/ed2k 等）依赖迅雷 .so，未初始化时抛
                // UnsatisfiedLinkError（Error 非 Exception），捕获 Throwable 降级为任务创建失败
                try {
                    taskId = XLTaskHelper.instance().addThunderTask(this.url, localSavePath, null);
                } catch (Throwable t) {
                    Log.w(TAG, "addThunderTask failed (engine not ready?): " + this.url, t);
                    taskId = 0L;
                }
            }
        }else if(this.torrentInfo != null) {
            if(this.currentPlayMediaIndex != -1) {
                try {
                    taskId = XLTaskHelper.instance().addTorrentTask(this.url, localSavePath, this.getTorrentDeselectedIndexs());
                } catch (Throwable t) {
                    // 原实现只捕获 Exception：UnsatisfiedLinkError 是 Error，不会被捕获会直接崩溃
                    Log.w(TAG, "addTorrentTask failed (engine not ready?): " + this.url, t);
                    taskId = 0L;
                }
            }
        }else {
            taskId = this.isLocalMedia || this.mIsLiveMedia ? -9999L : 0L;
        }
        Log.d(TAG, "startTask(" + this.url + "), taskId = " + taskId + ", index = " + currentPlayMediaIndex);
        return  taskId != 0L;
    }

    /**
     * 停止当前任务。deleteFiles=true 时连同缓存目录一起删除（原 stopTask 语义）；
     * 返回被停止任务的缓存目录（无任务或本地/直播媒体时返回 null）。
     */
    private String stopTaskInternal(boolean deleteFiles){
        if(this.taskId != 0L){
            boolean deletable = !this.isLocalMedia && !this.mIsLiveMedia;
            String savePath = deletable ? this.localSavePath : null;
            if(deletable){
                // #9：deleteTask/stopTask 均依赖迅雷 .so，未就绪时抛 UnsatisfiedLinkError（Error），
                // 捕获 Throwable 确保停止/销毁路径不崩溃（任务引用无论如何都置零）
                try {
                    if(deleteFiles){
                        XLTaskHelper.instance().deleteTask(this.taskId, this.localSavePath);
                    }else{
                        // 仅停止任务并保留文件（切集/切源场景，避免误删复用目录的缓存）
                        XLTaskHelper.instance().stopTask(this.taskId);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "stopTask failed (engine not ready?), taskId = " + this.taskId, t);
                }
            }
            Log.d(TAG, "stopTask(" + this.url + "), taskId = " + this.taskId + ", deleteFiles = " + deleteFiles);
            this.taskId = 0L;
            return savePath;
        }
        return null;
    }

    public void stopTask(){
        // 对外语义保持不变：停止任务并删除缓存目录
        this.stopTaskInternal(true);
    }
    public XLTaskInfo getTaskInfo(){
        if(this.taskId == 0L || this.isLocalMedia || this.mIsLiveMedia) return null;
        // #9：引擎未就绪时 getTaskInfo 抛 UnsatisfiedLinkError，捕获降级返回 null（进度条无数据，不崩溃）
        try {
            return XLTaskHelper.instance().getTaskInfo(this.taskId);
        } catch (Throwable t) {
            Log.w(TAG, "getTaskInfo failed (engine not ready?), taskId = " + this.taskId, t);
            return null;
        }
    }

    public String getName() {
        return name;
    }
}
