package tw.nekomimi.nekogram.helpers;

import static org.telegram.messenger.LocaleController.getString;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.TextUtils;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import tw.nekomimi.nekogram.SaveToDownloadReceiver;

/**
 * XNagram: "Download all media" of a chat.
 * <p>
 * Pages through the whole chat history with messages.search (the same request and filters
 * MediaDataController.loadMedia uses for the shared media tabs), then downloads the items one
 * at a time and hands each file to MediaController.saveFile, the same path as "Save to Gallery" /
 * "Save to Downloads" (custom save folder and per-chat subfolder settings apply).
 * <p>
 * Protected content is never saved: the menu item is hidden for chats with noforwards, and
 * single messages with noforwards are skipped.
 * <p>
 * Runs on its own thread, so it keeps going when the screen is left; progress and a cancel
 * button are shown in a dialog and in the existing "saving to downloads" notification.
 */
public class BulkMediaSaver implements NotificationCenter.NotificationCenterDelegate {

    public static final int MODE_PHOTOS_VIDEOS = 0;
    public static final int MODE_PHOTOS = 1;
    public static final int MODE_VIDEOS = 2;
    public static final int MODE_FILES = 3;

    private static final int PAGE_SIZE = 100;

    private static BulkMediaSaver running;

    private final int account;
    private final long dialogId;
    private final long mergeDialogId;
    private final long topicId;
    private final int mode;

    private volatile boolean cancelled;
    private volatile boolean finished;
    private volatile boolean scanning = true;
    private volatile int found;
    private volatile int total;
    private volatile int done;
    private volatile int saved;
    private volatile int skippedProtected;
    private volatile int currentPercent = -1;

    private AlertDialog progressDialog;
    private int notificationId = -1;

    private volatile String waitingFileName;
    private volatile CountDownLatch waitingFile;
    private volatile long lastFileActivity;

    private static final long STALL_TIMEOUT_MS = 120_000;

    /** True when this chat may be bulk-saved: not secret, not protected (noforwards). */
    public static boolean canUse(int account, long dialogId) {
        if (dialogId == 0 || DialogObject.isEncryptedDialog(dialogId)) {
            return false;
        }
        MessagesController controller = MessagesController.getInstance(account);
        if (controller.isPeerNoForwards(dialogId)) {
            return false;
        }
        if (dialogId < 0) {
            TLRPC.Chat chat = controller.getChat(-dialogId);
            if (chat == null || chat.noforwards || controller.isChatNoForwards(chat)) {
                return false;
            }
        }
        return true;
    }

    public static void show(BaseFragment fragment, long dialogId, long mergeDialogId, long topicId) {
        if (fragment == null) {
            return;
        }
        Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        if (running != null && !running.finished) {
            running.showProgressDialog(fragment);
            return;
        }
        if (!canUse(fragment.getCurrentAccount(), dialogId)) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 23 && (Build.VERSION.SDK_INT <= 28 || BuildVars.NO_SCOPED_STORAGE) && activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 4);
            return;
        }
        CharSequence[] items = new CharSequence[]{
                getString(R.string.XnDownloadAllPhotosVideos),
                getString(R.string.XnDownloadAllPhotos),
                getString(R.string.XnDownloadAllVideos),
                getString(R.string.XnDownloadAllFiles)
        };
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(getString(R.string.XnDownloadAllMedia));
        builder.setItems(items, (dialog, which) -> {
            if (running != null && !running.finished) {
                return;
            }
            BulkMediaSaver saver = new BulkMediaSaver(fragment.getCurrentAccount(), dialogId, mergeDialogId, topicId, which);
            running = saver;
            saver.showProgressDialog(fragment);
            saver.start();
        });
        builder.setNegativeButton(getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    private BulkMediaSaver(int account, long dialogId, long mergeDialogId, long topicId, int mode) {
        this.account = account;
        this.dialogId = dialogId;
        this.mergeDialogId = mergeDialogId;
        this.topicId = topicId;
        this.mode = mode;
    }

    private void showProgressDialog(BaseFragment fragment) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) {
            return;
        }
        if (progressDialog != null) {
            try {
                progressDialog.dismiss();
            } catch (Exception ignore) {
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(getString(R.string.XnDownloadAllMedia));
        builder.setMessage(progressText());
        builder.setPositiveButton(getString(R.string.XnDownloadAllBackground), null);
        builder.setNegativeButton(getString(R.string.Cancel), (dialog, which) -> cancel());
        progressDialog = builder.create();
        fragment.showDialog(progressDialog);
    }

    private String progressText() {
        if (scanning) {
            return LocaleController.formatString(R.string.XnDownloadAllScanning, found);
        }
        String text = LocaleController.formatString(R.string.XnDownloadAllProgress, Math.min(done + 1, total), total);
        // overall progress of the whole job (not the current file's download progress)
        if (total > 0) {
            text += " (%" + (int) (done * 100L / total) + ")";
        }
        return text;
    }

    private void updateUi() {
        AndroidUtilities.runOnUIThread(() -> {
            if (progressDialog != null && progressDialog.isShowing()) {
                progressDialog.setMessage(progressText());
            }
        });
    }

    private void cancel() {
        cancelled = true;
        String name = waitingFileName;
        if (name != null) {
            AndroidUtilities.runOnUIThread(() -> FileLoader.getInstance(account).cancelLoadFile(name));
        }
        CountDownLatch latch = waitingFile;
        if (latch != null) {
            latch.countDown();
        }
    }

    private void start() {
        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter center = NotificationCenter.getInstance(account);
            center.addObserver(this, NotificationCenter.fileLoaded);
            center.addObserver(this, NotificationCenter.fileLoadFailed);
            center.addObserver(this, NotificationCenter.fileLoadProgressChanged);
        });
        Thread thread = new Thread(() -> {
            try {
                run();
            } catch (Throwable e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(this::onFinished);
        }, "BulkMediaSaver");
        thread.start();
    }

    private void run() throws InterruptedException {
        ArrayList<TLRPC.Message> items = new ArrayList<>();
        collect(dialogId, true, items);
        if (mergeDialogId != 0 && !cancelled) {
            collect(mergeDialogId, false, items);
        }
        scanning = false;
        total = items.size();
        updateUi();
        if (cancelled || total == 0) {
            return;
        }

        final Context context = ApplicationLoader.applicationContext;
        AndroidUtilities.runOnUIThread(() -> {
            if (!finished) {
                notificationId = SaveToDownloadReceiver.createNotificationId();
                SaveToDownloadReceiver.showNotification(context, notificationId, total, this::cancel);
            }
        });

        FileLoader fileLoader = FileLoader.getInstance(account);
        for (int i = 0; i < items.size() && !cancelled; i++) {
            TLRPC.Message message = items.get(i);
            try {
                if (saveOne(fileLoader, context, message)) {
                    saved++;
                }
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                FileLog.e(e);
            }
            done = i + 1;
            currentPercent = -1;
            updateUi();
            final int percent = (int) (done * 100L / total);
            AndroidUtilities.runOnUIThread(() -> {
                if (notificationId >= 0 && !finished) {
                    SaveToDownloadReceiver.updateNotification(notificationId, percent);
                }
            });
        }
    }

    // region Scan

    private TLRPC.MessagesFilter createFilter() {
        switch (mode) {
            case MODE_PHOTOS:
                return new TLRPC.TL_inputMessagesFilterPhotos();
            case MODE_VIDEOS:
                return new TLRPC.TL_inputMessagesFilterVideo();
            case MODE_FILES:
                return new TLRPC.TL_inputMessagesFilterDocument();
            default:
                return new TLRPC.TL_inputMessagesFilterPhotoVideo();
        }
    }

    private void collect(long did, boolean main, ArrayList<TLRPC.Message> out) throws InterruptedException {
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.InputPeer peer = controller.getInputPeer(did);
        if (peer == null) {
            return;
        }
        int offsetId = 0;
        while (!cancelled) {
            TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
            req.peer = peer;
            req.q = "";
            req.limit = PAGE_SIZE;
            req.offset_id = offsetId;
            req.filter = createFilter();
            if (main && topicId != 0) {
                // same as MediaDataController.loadMedia
                if (did == UserConfig.getInstance(account).getClientUserId()) {
                    req.saved_peer_id = controller.getInputPeer(topicId);
                    req.flags |= 4;
                } else {
                    req.top_msg_id = (int) topicId;
                    req.flags |= 2;
                }
            }
            TLObject response = request(req);
            if (!(response instanceof TLRPC.messages_Messages)) {
                return;
            }
            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
            if (res.messages == null || res.messages.isEmpty()) {
                return;
            }
            int minId = Integer.MAX_VALUE;
            for (int i = 0; i < res.messages.size(); i++) {
                TLRPC.Message message = res.messages.get(i);
                if (message == null || message instanceof TLRPC.TL_messageEmpty) {
                    continue;
                }
                if (message.id > 0 && message.id < minId) {
                    minId = message.id;
                }
                if (message.noforwards) {
                    skippedProtected++;
                    continue;
                }
                if (hasSavableMedia(message)) {
                    out.add(message);
                }
            }
            found = out.size();
            updateUi();
            if (minId == Integer.MAX_VALUE || (offsetId != 0 && minId >= offsetId)) {
                return;
            }
            if (!(res instanceof TLRPC.TL_messages_messagesSlice) && !(res instanceof TLRPC.TL_messages_channelMessages)) {
                // messages.messages = the whole result in one answer
                return;
            }
            offsetId = minId;
        }
    }

    private static boolean hasSavableMedia(TLRPC.Message message) {
        TLRPC.MessageMedia media = MessageObject.getMedia(message);
        if (media == null || media.ttl_seconds != 0) {
            return false;
        }
        if (media instanceof TLRPC.TL_messageMediaPhoto) {
            return media.photo != null && media.photo.sizes != null && !media.photo.sizes.isEmpty();
        }
        if (media instanceof TLRPC.TL_messageMediaDocument) {
            return media.document != null;
        }
        return false;
    }

    private TLObject request(TLObject req) throws InterruptedException {
        for (int attempt = 0; attempt < 6 && !cancelled; attempt++) {
            final CountDownLatch latch = new CountDownLatch(1);
            final TLObject[] result = new TLObject[1];
            final TLRPC.TL_error[] err = new TLRPC.TL_error[1];
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                result[0] = response;
                err[0] = error;
                latch.countDown();
            });
            if (!latch.await(90, TimeUnit.SECONDS)) {
                continue;
            }
            if (result[0] != null) {
                return result[0];
            }
            int waitSeconds = 3;
            if (err[0] != null && err[0].text != null && err[0].text.startsWith("FLOOD_WAIT_")) {
                try {
                    waitSeconds = Math.min(300, Integer.parseInt(err[0].text.substring("FLOOD_WAIT_".length())) + 1);
                } catch (Exception ignore) {
                }
            }
            sleep(waitSeconds * 1000L);
        }
        return null;
    }

    private void sleep(long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!cancelled && System.currentTimeMillis() < end) {
            Thread.sleep(250);
        }
    }

    // endregion

    // region Download + save

    private boolean saveOne(FileLoader fileLoader, Context context, TLRPC.Message message) throws InterruptedException {
        TLRPC.MessageMedia media = MessageObject.getMedia(message);
        if (media == null) {
            return false;
        }
        final MessageObject messageObject = new MessageObject(account, message, false, false);
        final TLRPC.PhotoSize photoSize;
        final TLRPC.Document document;
        final TLObject attach;
        if (media instanceof TLRPC.TL_messageMediaPhoto) {
            photoSize = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.getPhotoSize(true), false, null, true);
            document = null;
            attach = photoSize;
        } else {
            photoSize = null;
            document = media.document;
            attach = document;
        }
        if (attach == null) {
            return false;
        }

        File file = fileLoader.getPathToMessage(message);
        if (file == null || !file.exists()) {
            final String fileName = FileLoader.getAttachFileName(attach);
            final CountDownLatch latch = new CountDownLatch(1);
            waitingFileName = fileName;
            waitingFile = latch;
            final TLRPC.Photo photo = media.photo;
            lastFileActivity = System.currentTimeMillis();
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    if (photoSize != null) {
                        ImageLocation location = ImageLocation.getForPhoto(photoSize, photo);
                        if (location == null) {
                            latch.countDown();
                            return;
                        }
                        fileLoader.loadFile(location, messageObject, "jpg", FileLoader.PRIORITY_NORMAL, 0);
                    } else {
                        fileLoader.loadFile(document, messageObject, FileLoader.PRIORITY_NORMAL, 0);
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                    latch.countDown();
                }
            });
            while (!cancelled && !latch.await(1, TimeUnit.SECONDS)) {
                // wait for fileLoaded / fileLoadFailed; give up on a file that makes no progress
                if (System.currentTimeMillis() - lastFileActivity > STALL_TIMEOUT_MS) {
                    AndroidUtilities.runOnUIThread(() -> fileLoader.cancelLoadFile(fileName));
                    break;
                }
            }
            waitingFileName = null;
            waitingFile = null;
            if (cancelled) {
                return false;
            }
            file = fileLoader.getPathToMessage(message);
            if (file == null || !file.exists()) {
                file = fileLoader.getPathToAttach(attach, true);
            }
            if (file == null || !file.exists()) {
                file = fileLoader.getPathToAttach(attach, false);
            }
        }
        if (file == null || !file.exists()) {
            return false;
        }

        int type;
        String name = null;
        String mime = null;
        if (photoSize != null) {
            type = 0;
        } else if (mode != MODE_FILES && messageObject.isVideo()) {
            // On Android 10+ saveFile picks Pictures/Movies by mime type; type 0 avoids a
            // per-file notification. Older versions need the explicit video type.
            type = Build.VERSION.SDK_INT >= 29 ? 0 : 1;
        } else {
            type = 2;
            name = FileLoader.getDocumentFileName(document);
            mime = document.mime_type;
            if (TextUtils.isEmpty(name)) {
                name = file.getName();
            }
        }
        final CountDownLatch savedLatch = new CountDownLatch(1);
        final boolean[] ok = new boolean[1];
        MediaController.saveFile(messageObject, file.getAbsolutePath(), context, type, name, mime, uri -> {
            ok[0] = true;
            savedLatch.countDown();
        }, false);
        // saveFile reports only success; give it time proportional to the file size
        long timeoutSeconds = 30 + file.length() / (2L * 1024 * 1024);
        savedLatch.await(timeoutSeconds, TimeUnit.SECONDS);
        return ok[0];
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (args == null || args.length == 0 || !(args[0] instanceof String)) {
            return;
        }
        String fileName = (String) args[0];
        if (!fileName.equals(waitingFileName)) {
            return;
        }
        if (id == NotificationCenter.fileLoaded || id == NotificationCenter.fileLoadFailed) {
            CountDownLatch latch = waitingFile;
            if (latch != null) {
                latch.countDown();
            }
        } else if (id == NotificationCenter.fileLoadProgressChanged && args.length >= 3) {
            lastFileActivity = System.currentTimeMillis();
            try {
                long loaded = (Long) args[1];
                long size = (Long) args[2];
                if (size > 0) {
                    int percent = (int) (loaded * 100 / size);
                    if (percent != currentPercent) {
                        currentPercent = percent;
                        if (progressDialog != null && progressDialog.isShowing()) {
                            progressDialog.setMessage(progressText());
                        }
                    }
                }
            } catch (Exception ignore) {
            }
        }
    }

    // endregion

    private void onFinished() {
        finished = true;
        if (running == this) {
            running = null;
        }
        NotificationCenter center = NotificationCenter.getInstance(account);
        center.removeObserver(this, NotificationCenter.fileLoaded);
        center.removeObserver(this, NotificationCenter.fileLoadFailed);
        center.removeObserver(this, NotificationCenter.fileLoadProgressChanged);
        if (notificationId >= 0) {
            SaveToDownloadReceiver.cancelNotification(notificationId);
        }
        if (progressDialog != null) {
            try {
                progressDialog.dismiss();
            } catch (Exception ignore) {
            }
            progressDialog = null;
        }
        String text;
        if (total == 0 && !cancelled) {
            text = getString(R.string.XnDownloadAllNothing);
        } else {
            text = LocaleController.formatString(R.string.XnDownloadAllDone, saved, total);
        }
        if (skippedProtected > 0) {
            text += "\n" + LocaleController.formatString(R.string.XnDownloadAllSkipped, skippedProtected);
        }
        try {
            Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
