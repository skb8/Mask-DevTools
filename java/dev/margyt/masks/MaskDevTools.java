package dev.margyt.masks;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.ContentResolver;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.JsonReader;
import android.util.JsonToken;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import cat.narezany.margyt.plugin.MargyPlugin;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MaskDevTools extends MargyPlugin {
    private volatile Session session;

    @Override public boolean onOpenSettings(Activity activity) {
        if (session != null) session.close();
        session = new Session(activity);
        session.scan();
        return true;
    }

    @Override public void onStop() {
        Session previous = session;
        session = null;
        if (previous != null) previous.activity.runOnUiThread(previous::close);
    }

    private interface Job<T> {
        T run() throws IOException;
    }

    private interface Result<T> {
        void show(T value);
    }

    private final class Session {
        final Activity activity;
        final Application context;
        final File backups;
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final DocumentPicker.Lifecycle lifecycle = new DocumentPicker.Lifecycle() {
            @Override public void onActivityDestroyed(Activity destroyed) {
                if (destroyed != activity) return;
                close();
                if (session == Session.this) session = null;
            }
        };
        AlertDialog window;
        AlertDialog progress;
        boolean closed;

        Session(Activity activity) {
            this.activity = activity;
            context = activity.getApplication();
            backups = new File(context.getNoBackupFilesDir(), "maskdevtools-originals");
            context.registerActivityLifecycleCallbacks(lifecycle);
        }

        void close() {
            if (closed) return;
            closed = true;
            context.unregisterActivityLifecycleCallbacks(lifecycle);
            worker.shutdownNow();
            if (!activity.isDestroyed()) DocumentPicker.cancel(activity);
            if (progress != null) progress.dismiss();
            if (window != null) window.dismiss();
        }

        boolean alive() {
            return !closed && !activity.isFinishing() && !activity.isDestroyed();
        }

        <T> void run(String title, Job<T> job, Result<T> result) {
            if (!alive() || progress != null) return;
            progress = new AlertDialog.Builder(activity).setMessage(title)
                    .setCancelable(false).show();
            worker.execute(() -> {
                try {
                    T value = job.run();
                    activity.runOnUiThread(() -> {
                        endProgress();
                        if (alive()) result.show(value);
                    });
                } catch (IOException | RuntimeException error) {
                    activity.runOnUiThread(() -> {
                        endProgress();
                        if (alive()) message("Ошибка", error.getMessage());
                    });
                }
            });
        }

        void endProgress() {
            if (progress != null) {
                progress.dismiss();
                progress = null;
            }
        }

        void scan() {
            run("Поиск эффектов…", () -> {
                List<EffectFiles.Pack> packs = new ArrayList<>();
                File root = new File(context.getFilesDir().getCanonicalFile(), "effect");
                if (root.equals(root.getCanonicalFile())) {
                    EffectFiles.discover("files/effect", root, packs);
                }
                Collections.sort(packs, (left, right) -> {
                    int date = Long.compare(right.changed, left.changed);
                    return date != 0 ? date : left.label().compareTo(right.label());
                });
                return packs;
            }, this::showPacks);
        }

        void showPacks(List<EffectFiles.Pack> packs) {
            if (packs.isEmpty()) {
                show(new AlertDialog.Builder(activity).setTitle("Mask DevTools")
                        .setMessage("Откройте камеру TikTok, выберите эффект и дождитесь его "
                                + "загрузки. Затем вернитесь в плагин и обновите список.")
                        .setPositiveButton("Обновить", (dialog, which) -> scan())
                        .setNegativeButton("Закрыть", null));
                return;
            }
            DateFormat date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
            List<String> labels = new ArrayList<>();
            for (EffectFiles.Pack pack : packs) {
                labels.add(pack.label() + "\n" + date.format(new Date(pack.changed)));
            }
            show(new AlertDialog.Builder(activity).setTitle("Эффекты в кэше")
                    .setView(searchList("Фильтр по имени папки", labels,
                            index -> openPack(packs.get(index))))
                    .setPositiveButton("Обновить", (dialog, which) -> scan())
                    .setNegativeButton("Закрыть", null));
        }

        void openPack(EffectFiles.Pack pack) {
            run("Чтение папки…", () -> EffectFiles.list(pack), files -> {
                if (files.isEmpty()) {
                    message("Папка пуста", "Обновите список после загрузки эффекта.");
                    return;
                }
                List<String> labels = new ArrayList<>();
                for (File file : files) labels.add(pack.name(file));
                AlertDialog browser = show(new AlertDialog.Builder(activity)
                        .setTitle(pack.directory.getName())
                        .setView(searchList("Фильтр по пути файла", labels,
                                index -> openFile(pack, files.get(index))))
                        .setPositiveButton("Экспорт ZIP", null)
                        .setNegativeButton("К эффектам", (dialog, which) -> scan()));
                browser.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v ->
                        export(pack.directory.getName() + ".zip", "application/zip",
                                destination -> EffectFiles.exportPack(pack, destination)));
            });
        }

        void openFile(EffectFiles.Pack pack, File file) {
            run("Чтение файла…", () -> inspect(pack, file), result -> showFile(pack, file, result));
        }

        FileView inspect(EffectFiles.Pack pack, File file) throws IOException {
            EffectFiles.current(pack, file);
            long length = file.length();
            if (EffectFiles.isText(file) && length <= EffectFiles.TEXT_LIMIT) {
                byte[] data = EffectFiles.read(file, EffectFiles.TEXT_LIMIT);
                try {
                    return new FileView(length, EffectFiles.utf8(data), null,
                            EffectFiles.digest(data), EffectFiles.TEXT_LIMIT);
                } catch (IOException binary) {
                    return new FileView(length, null, null, null, 0);
                }
            }
            if (EffectFiles.isImage(file) && length <= EffectFiles.ASSET_LIMIT) {
                byte[] data = EffectFiles.read(file, EffectFiles.ASSET_LIMIT);
                BitmapFactory.Options options = imageOptions(data);
                if (!validImage(options, file)) return new FileView(length, null, null, null, 0);
                int size = Math.max(options.outWidth, options.outHeight);
                options.inSampleSize = 1;
                while (size / options.inSampleSize > 900) options.inSampleSize *= 2;
                options.inJustDecodeBounds = false;
                Bitmap image = BitmapFactory.decodeByteArray(data, 0, data.length, options);
                return new FileView(length, null, image, EffectFiles.digest(data),
                        EffectFiles.ASSET_LIMIT);
            }
            if (length <= EffectFiles.ASSET_LIMIT
                    && EffectFiles.hasAssetSignature(file, EffectFiles.header(file))) {
                byte[] data = EffectFiles.read(file, EffectFiles.ASSET_LIMIT);
                return new FileView(length, null, null, EffectFiles.digest(data),
                        EffectFiles.ASSET_LIMIT);
            }
            return new FileView(length, null, null, null, 0);
        }

        void showFile(EffectFiles.Pack pack, File file, FileView value) {
            List<String> actions = new ArrayList<>();
            List<Runnable> callbacks = new ArrayList<>();
            if (value.text != null) {
                actions.add("Редактировать текст");
                callbacks.add(() -> editText(pack, file, value));
            }
            if (value.bitmap != null) {
                actions.add("Предпросмотр");
                callbacks.add(() -> previewImage(pack, file, value));
            }
            if (value.limit == EffectFiles.ASSET_LIMIT) {
                actions.add("Заменить ассет…");
                callbacks.add(() -> replaceAsset(pack, file, value));
            }
            if (value.hash != null && EffectFiles.hasBackup(backups, file)) {
                actions.add("Восстановить оригинал…");
                callbacks.add(() -> confirm("Восстановить оригинал?", pack.name(file), () ->
                        run("Восстановление…", () -> {
                            EffectFiles.restore(pack, file, backups, value.hash, value.limit);
                            return true;
                        }, restored -> saved(pack, file, "Оригинал восстановлен"))));
            }
            actions.add("Экспорт файла…");
            callbacks.add(() -> export(file.getName(), "application/octet-stream", destination -> {
                try (InputStream in = new FileInputStream(EffectFiles.current(pack, file))) {
                    EffectFiles.copy(in, destination, 512L * 1024 * 1024);
                }
            }));

            LinearLayout view = column();
            TextView info = new TextView(activity);
            info.setText(pack.name(file) + "\n" + value.length + " байт");
            info.setTextIsSelectable(true);
            view.addView(info);
            for (int i = 0; i < actions.size(); i++) {
                Button button = new Button(activity);
                button.setAllCaps(false);
                button.setText(actions.get(i));
                Runnable action = callbacks.get(i);
                button.setOnClickListener(v -> action.run());
                view.addView(button);
            }
            show(new AlertDialog.Builder(activity).setTitle("Файл эффекта").setView(view)
                    .setNegativeButton("К файлам", (dialog, which) -> openPack(pack)));
        }

        void editText(EffectFiles.Pack pack, File file, FileView value) {
            EditText edit = new EditText(activity);
            edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            edit.setTypeface(Typeface.MONOSPACE);
            edit.setTextSize(13);
            edit.setGravity(Gravity.TOP | Gravity.START);
            edit.setHorizontallyScrolling(true);
            edit.setText(value.text);
            edit.setSelection(0);
            LinearLayout view = column();
            view.addView(edit, new LinearLayout.LayoutParams(-1, dp(300)));
            AlertDialog editor = show(new AlertDialog.Builder(activity)
                    .setTitle(file.getName()).setView(view)
                    .setPositiveButton("Сохранить", null)
                    .setNegativeButton("К файлу", (dialog, which) -> openFile(pack, file)));
            editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String content = edit.getText().toString();
                confirm("Записать изменения в кэш?", pack.name(file), () ->
                        run("Сохранение…", () -> {
                            byte[] data = content.getBytes(StandardCharsets.UTF_8);
                            if (data.length > EffectFiles.TEXT_LIMIT) {
                                throw new IOException("Текст превышает 192 КиБ");
                            }
                            EffectFiles.utf8(data);
                            String extension = EffectFiles.extension(file);
                            if ("json".equals(extension) || "gltf".equals(extension)) {
                                validateJson(content);
                            }
                            return EffectFiles.replace(pack, file, backups, value.hash, data,
                                    EffectFiles.TEXT_LIMIT);
                        }, changed -> saved(pack, file,
                                changed ? "Файл сохранён в кэше" : "Изменений нет")));
            });
        }

        void previewImage(EffectFiles.Pack pack, File file, FileView value) {
            ImageView image = new ImageView(activity);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setImageBitmap(value.bitmap);
            image.setContentDescription(file.getName());
            LinearLayout body = column();
            body.addView(image, new LinearLayout.LayoutParams(-1, dp(300)));
            show(new AlertDialog.Builder(activity).setTitle(file.getName()).setView(body)
                    .setNegativeButton("К файлу", (dialog, which) -> openFile(pack, file)));
        }

        void replaceAsset(EffectFiles.Pack pack, File file, FileView value) {
            boolean image = EffectFiles.isImage(file);
            Intent intent = documentIntent(Intent.ACTION_OPEN_DOCUMENT, image ? "image/*" : "*/*");
            pick(intent, uri -> confirm("Заменить ассет?", pack.name(file), () ->
                    run("Замена ассета…", () -> {
                        byte[] data;
                        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                            if (in == null) throw new IOException("Файл недоступен");
                            data = EffectFiles.read(in, EffectFiles.ASSET_LIMIT);
                        }
                        boolean valid = image ? validImage(imageOptions(data), file)
                                : EffectFiles.hasAssetSignature(file, data);
                        if (!valid) {
                            throw new IOException(image
                                    ? "Выберите изображение того же формата до 8192 × 8192 пикселей"
                                    : "Выберите файл в формате " + EffectFiles.extension(file));
                        }
                        return EffectFiles.replace(pack, file, backups, value.hash, data,
                                EffectFiles.ASSET_LIMIT);
                    }, changed -> saved(pack, file,
                            changed ? "Ассет заменён в кэше" : "Изменений нет"))));
        }

        void saved(EffectFiles.Pack pack, File file, String result) {
            Toast.makeText(activity, result, Toast.LENGTH_SHORT).show();
            openFile(pack, file);
        }

        void export(String name, String mime, Export operation) {
            Intent intent = documentIntent(Intent.ACTION_CREATE_DOCUMENT, mime)
                    .putExtra(Intent.EXTRA_TITLE, name);
            pick(intent, uri -> run("Экспорт…", () -> {
                ContentResolver resolver = context.getContentResolver();
                try (OutputStream out = resolver.openOutputStream(uri)) {
                    if (out == null) throw new IOException("Не удалось открыть файл для записи");
                    operation.write(out);
                } catch (IOException | RuntimeException error) {
                    try {
                        DocumentsContract.deleteDocument(resolver, uri);
                    } catch (IOException | RuntimeException ignored) {
                        // The provider may not allow deletion.
                    }
                    throw error;
                }
                return name;
            }, ignored -> Toast.makeText(activity, "Экспорт завершён", Toast.LENGTH_SHORT).show()));
        }

        void pick(Intent intent, Result<Uri> result) {
            if (Build.VERSION.SDK_INT < 26) {
                message("Выбор файла недоступен", "Для импорта и экспорта нужен Android 8 или новее.");
                return;
            }
            try {
                DocumentPicker.launch(activity, intent, uri -> {
                    if (alive()) result.show(uri);
                });
            } catch (IllegalStateException | android.content.ActivityNotFoundException error) {
                message("Выбор файла недоступен", error.getMessage());
            }
        }

        void confirm(String title, String path, Runnable action) {
            new AlertDialog.Builder(activity).setTitle(title).setMessage(path)
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Подтвердить", (dialog, which) -> {
                        if (alive()) action.run();
                    }).show();
        }

        AlertDialog show(AlertDialog.Builder builder) {
            if (window != null) window.dismiss();
            window = builder.show();
            window.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            return window;
        }

        void message(String title, String text) {
            new AlertDialog.Builder(activity).setTitle(title)
                    .setMessage(text == null ? "Операция не выполнена" : text)
                    .setPositiveButton("ОК", null).show();
        }

        LinearLayout column() {
            LinearLayout view = new LinearLayout(activity);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setPadding(dp(18), dp(10), dp(18), dp(8));
            return view;
        }

        LinearLayout searchList(String hint, List<String> labels, Result<Integer> select) {
            LinearLayout view = column();
            EditText filter = new EditText(activity);
            filter.setSingleLine(true);
            filter.setTextSize(14);
            filter.setHint(hint);
            view.addView(filter, new LinearLayout.LayoutParams(-1, -2));
            ListView list = new ListView(activity);
            view.addView(list, new LinearLayout.LayoutParams(-1, dp(300)));
            List<Integer> indices = new ArrayList<>();
            ArrayAdapter<String> adapter = new ArrayAdapter<>(activity,
                    android.R.layout.simple_list_item_1, new ArrayList<>());
            adapter.setNotifyOnChange(false);
            list.setAdapter(adapter);
            Result<String> apply = query -> {
                String needle = query.toLowerCase(Locale.ROOT).trim();
                indices.clear();
                adapter.clear();
                for (int i = 0; i < labels.size(); i++) {
                    String label = labels.get(i);
                    if (label.toLowerCase(Locale.ROOT).contains(needle)) {
                        indices.add(i);
                        adapter.add(label);
                    }
                }
                adapter.notifyDataSetChanged();
            };
            filter.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count,
                                                       int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before,
                                                   int count) {
                    apply.show(s.toString());
                }
                @Override public void afterTextChanged(Editable s) {}
            });
            list.setOnItemClickListener((parent, item, position, id) ->
                    select.show(indices.get(position)));
            apply.show("");
            return view;
        }

        int dp(int value) {
            return Math.round(value * activity.getResources().getDisplayMetrics().density);
        }
    }

    private interface Export {
        void write(OutputStream out) throws IOException;
    }

    private static final class FileView {
        final long length;
        final String text;
        final Bitmap bitmap;
        final byte[] hash;
        final int limit;

        FileView(long length, String text, Bitmap bitmap, byte[] hash, int limit) {
            this.length = length;
            this.text = text;
            this.bitmap = bitmap;
            this.hash = hash;
            this.limit = limit;
        }
    }

    private static Intent documentIntent(String action, String mime) {
        return new Intent(action).setType(mime).addCategory(Intent.CATEGORY_OPENABLE);
    }

    private static BitmapFactory.Options imageOptions(byte[] data) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, options);
        return options;
    }

    private static boolean validImage(BitmapFactory.Options options, File file) {
        if (options.outWidth <= 0 || options.outHeight <= 0
                || options.outWidth > 8192 || options.outHeight > 8192) return false;
        String extension = EffectFiles.extension(file);
        String mime = "jpg".equals(extension) ? "image/jpeg" : "image/" + extension;
        return mime.equals(options.outMimeType) || ("bmp".equals(extension)
                && "image/x-ms-bmp".equals(options.outMimeType));
    }

    private static void validateJson(String content) throws IOException {
        if (content.startsWith("\uFEFF")) content = content.substring(1);
        try (JsonReader reader = new JsonReader(new StringReader(content))) {
            reader.skipValue();
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IOException("После JSON есть лишние данные");
            }
        } catch (IOException | IllegalStateException error) {
            throw new IOException("Проверьте синтаксис JSON: " + error.getMessage(), error);
        }
    }
}
