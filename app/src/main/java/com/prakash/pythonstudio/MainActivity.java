package com.prakash.pythonstudio;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public class MainActivity extends Activity {
    private static final int PICK_PROJECT_FOLDER = 4101;
    private static final String PREFS = "python_studio";
    private static final String PROJECTS_KEY = "projects";
    private static final String TERMUX_PACKAGE = "com.termux";
    private static final String RUN_PERMISSION = "com.termux.permission.RUN_COMMAND";
    private static final String TERMUX_PYTHON = "/data/data/com.termux/files/usr/bin/python3";
    private static final String TERMUX_HOME = "/data/data/com.termux/files/home";

    private static final int BLUE = Color.rgb(40, 120, 200);
    private static final int BG = Color.rgb(244, 247, 251);
    private static final int TEXT = Color.rgb(25, 39, 56);
    private static final int MUTED = Color.rgb(101, 117, 137);
    private static final int LINE = Color.rgb(225, 233, 242);
    private static final int GREEN = Color.rgb(28, 132, 91);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences preferences;
    private LinearLayout content;
    private final List<Project> projects = new ArrayList<>();

    private static final String SETUP_COMMAND = "pkg install python -y\n" +
            "mkdir -p ~/.termux\n" +
            "touch ~/.termux/termux.properties\n" +
            "sed -i '/^[[:space:]]*allow-external-apps[[:space:]]*=/d' ~/.termux/termux.properties\n" +
            "printf '\\nallow-external-apps=true\\n' >> ~/.termux/termux.properties\n" +
            "termux-reload-settings\n" +
            "termux-setup-storage";

    /*
     * IMPORTANT LIFECYCLE DESIGN
     *
     * The START controller runs as a Termux APP_SHELL background task. After it has
     * prepared the virtual environment, it replaces itself with the actual app.py
     * process using os.execvpe(). The server therefore remains the live command
     * owned/tracked by TermuxService. Do not change this back to subprocess.Popen()
     * with start_new_session=True: that detaches the web server from the Termux task.
     *
     * STOP is a separate short Termux task. It reads the saved PID, verifies that the
     * PID still belongs to this project's app.py, and sends SIGTERM (then SIGKILL only
     * as a fallback). The PID is preserved across execvpe(), so it remains valid.
     */
    private static final String CONTROL_SCRIPT = """
            import sys, os, pathlib, hashlib, subprocess, signal, time, traceback

            action = sys.argv[1]
            root = pathlib.Path(sys.argv[2]).resolve()
            port = str(sys.argv[3])
            app = root / 'app.py'

            key = hashlib.sha256(str(root).encode('utf-8')).hexdigest()[:20]
            state = pathlib.Path.home() / '.cache' / 'python-studio' / key
            state.mkdir(parents=True, exist_ok=True)
            pid_file = state / 'server.pid'
            log_file = root / '.python-studio.log'
            venv = state / 'venv'
            venv_python = venv / 'bin' / 'python'

            def process_running(pid):
                try:
                    fields = (pathlib.Path('/proc') / str(pid) / 'stat').read_text().split()
                    return len(fields) > 2 and fields[2] != 'Z'
                except (FileNotFoundError, ProcessLookupError, PermissionError, ValueError):
                    return False

            def is_this_project_server(pid):
                try:
                    cmdline = (pathlib.Path('/proc') / str(pid) / 'cmdline').read_bytes().split(b'\\0')
                    return str(app).encode('utf-8') in cmdline and str(venv_python).encode('utf-8') in cmdline
                except (FileNotFoundError, ProcessLookupError, PermissionError, OSError):
                    return False

            def remove_pid_file():
                try:
                    pid_file.unlink()
                except FileNotFoundError:
                    pass

            def stop_server():
                if not pid_file.exists():
                    print('No saved server process was found.')
                    return

                try:
                    pid = int(pid_file.read_text().strip())
                except (ValueError, OSError):
                    remove_pid_file()
                    print('Removed an invalid server PID file.')
                    return

                if pid <= 1 or not process_running(pid) or not is_this_project_server(pid):
                    remove_pid_file()
                    print('Server is already stopped; removed stale PID file.')
                    return

                try:
                    os.kill(pid, signal.SIGTERM)
                except ProcessLookupError:
                    remove_pid_file()
                    print('Server is already stopped.')
                    return

                deadline = time.monotonic() + 5.0
                while time.monotonic() < deadline:
                    if not process_running(pid) or not is_this_project_server(pid):
                        remove_pid_file()
                        print('Python server stopped gracefully.')
                        return
                    time.sleep(0.1)

                # Only force-kill when the PID still identifies this exact project.
                if process_running(pid) and is_this_project_server(pid):
                    try:
                        os.kill(pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass

                time.sleep(0.2)
                remove_pid_file()
                print('Python server stop signal sent.')

            if action == 'stop':
                stop_server()
                raise SystemExit(0)

            if action != 'start':
                raise SystemExit('Unknown Python Studio action.')

            if not root.is_dir():
                raise SystemExit('The selected project folder is unavailable: ' + str(root))
            if not app.is_file():
                raise SystemExit('app.py was not found in the selected project folder.')

            try:
                requested_port = int(port)
            except ValueError:
                raise SystemExit('Invalid server port: ' + port)
            if requested_port < 1 or requested_port > 65535:
                raise SystemExit('Server port must be between 1 and 65535.')

            if pid_file.exists():
                try:
                    old_pid = int(pid_file.read_text().strip())
                except (ValueError, OSError):
                    old_pid = -1

                if old_pid > 1 and process_running(old_pid) and is_this_project_server(old_pid):
                    print('This Python project is already running with PID ' + str(old_pid))
                    raise SystemExit(0)

                remove_pid_file()

            log_handle = None
            try:
                log_handle = open(log_file, 'a', encoding='utf-8', buffering=1)
                print('', file=log_handle)
                print('=== Python Studio start: ' + time.strftime('%Y-%m-%d %H:%M:%S') + ' ===', file=log_handle)
                print('Project: ' + str(root), file=log_handle)
                print('Port configured in Python Studio: ' + str(requested_port), file=log_handle)

                if not venv_python.exists():
                    print('Creating project virtual environment...', file=log_handle)
                    subprocess.run(
                        [sys.executable, '-m', 'venv', str(venv)],
                        stdout=log_handle,
                        stderr=subprocess.STDOUT,
                        check=True
                    )

                requirements = root / 'requirements.txt'
                stamp = state / 'requirements.sha256'
                if requirements.is_file():
                    digest = hashlib.sha256(requirements.read_bytes()).hexdigest()
                    previous = stamp.read_text().strip() if stamp.exists() else ''
                    if digest != previous:
                        print('Installing requirements.txt...', file=log_handle)
                        subprocess.run(
                            [str(venv_python), '-m', 'pip', 'install', '-r', str(requirements)],
                            stdout=log_handle,
                            stderr=subprocess.STDOUT,
                            check=True
                        )
                        stamp.write_text(digest)
                else:
                    print('No requirements.txt found; skipping package installation.', file=log_handle)

                env = os.environ.copy()
                env['PYTHONUNBUFFERED'] = '1'
                env['PYTHONUTF8'] = '1'
                env['PORT'] = str(requested_port)
                env['APP_PORT'] = str(requested_port)

                # Save the current controller PID. execvpe() below preserves this PID.
                temporary_pid_file = pid_file.with_name('server.pid.tmp')
                temporary_pid_file.write_text(str(os.getpid()))
                os.replace(temporary_pid_file, pid_file)

                print('Starting app.py as the Termux-managed background task...', file=log_handle)
                print('Server process PID: ' + str(os.getpid()), file=log_handle)
                log_handle.flush()

                # Keep stdout/stderr connected to this project's log after exec.
                os.dup2(log_handle.fileno(), 1)
                os.dup2(log_handle.fileno(), 2)
                os.set_inheritable(1, True)
                os.set_inheritable(2, True)

                # The Termux APP_SHELL task now becomes the actual Python server.
                # No detached child process is created.
                os.chdir(str(root))
                os.execvpe(str(venv_python), [str(venv_python), str(app)], env)

            except BaseException:
                if log_handle is not None:
                    traceback.print_exc(file=log_handle)
                    log_handle.flush()
                remove_pid_file()
                raise
            """;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        loadProjects();
        buildScreen();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Refresh only the UI status. Never stop a Termux server when this Activity
        // pauses, backgrounds, or is destroyed.
        if (content != null) renderProjects();
    }

    private void buildScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(18), dp(20), dp(30));
        scroll.addView(page);

        LinearLayout header = row();
        TextView appIcon = text("Py", 17, Color.WHITE, true);
        appIcon.setGravity(Gravity.CENTER);
        appIcon.setBackground(round(BLUE, 14));
        header.addView(appIcon, new LinearLayout.LayoutParams(dp(46), dp(46)));

        LinearLayout titles = column();
        titles.setPadding(dp(12), 0, 0, 0);
        titles.addView(text("Python Studio", 20, TEXT, true));
        titles.addView(text("Local Python projects · Termux engine", 12, MUTED, false));
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView local = text("LOCAL", 10, GREEN, true);
        local.setPadding(dp(10), dp(7), dp(10), dp(7));
        local.setBackground(round(Color.rgb(229, 246, 238), 40));
        header.addView(local);
        page.addView(header);

        TextView heading = text("Run your Python projects\nwithout opening the terminal.", 27, TEXT, true);
        heading.setPadding(0, dp(28), 0, dp(7));
        page.addView(heading);

        TextView subtitle = text(
                "Connect once, choose a project, then use START and STOP here. Python runs in your existing Termux installation.",
                14, MUTED, false);
        page.addView(subtitle);

        page.addView(sectionTitle("TERMUX CONNECTION", "One-time setup"));

        LinearLayout setupCard = card();
        setupCard.addView(text("1. Run this once in Termux", 15, TEXT, true));

        TextView command = text(SETUP_COMMAND, 11, Color.rgb(231, 240, 249), false);
        command.setTypeface(Typeface.MONOSPACE);
        command.setPadding(dp(13), dp(12), dp(13), dp(12));
        command.setBackground(round(Color.rgb(28, 40, 55), 12));
        LinearLayout.LayoutParams commandLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        commandLp.topMargin = dp(10);
        setupCard.addView(command, commandLp);

        Button copy = button("Copy setup command", BLUE, Color.WHITE);
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        copyLp.topMargin = dp(10);
        setupCard.addView(copy, copyLp);
        copy.setOnClickListener(v -> {
            ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText("Python Studio Termux setup", SETUP_COMMAND));
            toast("Setup command copied");
        });

        TextView note = text(
                "2. Install Python Studio's Run commands in Termux permission from Android App Info. Termux must also have shared-storage access.",
                12, MUTED, false);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.topMargin = dp(12);
        setupCard.addView(note, noteLp);

        Button permission = button("Open Python Studio permissions", Color.rgb(235, 242, 250), BLUE);
        LinearLayout.LayoutParams permissionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        permissionLp.topMargin = dp(10);
        setupCard.addView(permission, permissionLp);
        permission.setOnClickListener(v -> openOwnAppSettings());
        page.addView(setupCard);

        LinearLayout projectHeader = row();
        projectHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView projectsTitle = text("MY PROJECTS", 12, MUTED, true);
        projectHeader.addView(projectsTitle,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        Button add = button("＋  Add project", BLUE, Color.WHITE);
        add.setPadding(dp(14), dp(9), dp(14), dp(9));
        projectHeader.addView(add);
        add.setOnClickListener(v -> pickProjectFolder());

        LinearLayout.LayoutParams projectHeaderLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        projectHeaderLp.topMargin = dp(27);
        projectHeaderLp.bottomMargin = dp(12);
        page.addView(projectHeader, projectHeaderLp);

        content = column();
        page.addView(content);

        TextView footer = text(
                "Python Studio controls Termux through its official RunCommandService. Servers run as Termux-managed background tasks. No cloud service is used.",
                11, MUTED, false);
        footer.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = dp(24);
        page.addView(footer, footerLp);

        setContentView(scroll);
        renderProjects();
    }

    private void renderProjects() {
        if (content == null) return;
        content.removeAllViews();

        if (projects.isEmpty()) {
            LinearLayout empty = card();
            TextView title = text("No projects added yet", 16, TEXT, true);
            title.setGravity(Gravity.CENTER);
            empty.addView(title);

            TextView info = text(
                    "Add the folder that contains your app.py file. requirements.txt is detected automatically.",
                    13, MUTED, false);
            info.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            infoLp.topMargin = dp(7);
            empty.addView(info, infoLp);
            content.addView(empty);
            return;
        }

        for (Project project : projects) {
            LinearLayout item = card();

            LinearLayout nameRow = row();
            nameRow.setGravity(Gravity.CENTER_VERTICAL);
            nameRow.addView(text(project.name, 17, TEXT, true),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView status = text("Checking…", 11, MUTED, true);
            nameRow.addView(status);
            item.addView(nameRow);

            TextView path = text(project.path, 11, MUTED, false);
            path.setPadding(0, dp(5), 0, 0);
            item.addView(path);

            LinearLayout meta = row();
            meta.setPadding(0, dp(11), 0, dp(12));
            meta.addView(chip("app.py"));
            if (project.hasRequirements) meta.addView(chip("requirements.txt"));
            meta.addView(chip("Port " + project.port));
            item.addView(meta);

            LinearLayout actions = row();
            Button start = button("▶  START", GREEN, Color.WHITE);
            Button stop = button("■  STOP", Color.rgb(244, 238, 238), Color.rgb(165, 67, 67));
            Button remove = button("Remove", Color.rgb(240, 244, 248), MUTED);

            actions.addView(start, new LinearLayout.LayoutParams(0, dp(45), 1));
            LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(0, dp(45), 1);
            stopLp.leftMargin = dp(8);
            actions.addView(stop, stopLp);
            LinearLayout.LayoutParams removeLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(45));
            removeLp.leftMargin = dp(8);
            actions.addView(remove, removeLp);
            item.addView(actions);
            content.addView(item);

            updateStatus(project, status);
            start.setOnClickListener(v -> startProject(project, status));
            stop.setOnClickListener(v -> stopProject(project, status));
            remove.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle("Remove project?")
                    .setMessage("This only removes it from Python Studio. Your project files will not be deleted.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Remove", (d, w) -> {
                        projects.remove(project);
                        saveProjects();
                        renderProjects();
                    })
                    .show());
        }
    }

    private void updateStatus(Project project, TextView target) {
        new Thread(() -> {
            boolean running = portOpen(project.port);
            runOnUiThread(() -> {
                if (!isFinishing()) {
                    target.setText(running ? "● RUNNING" : "○ STOPPED");
                    target.setTextColor(running ? GREEN : MUTED);
                }
            });
        }).start();
    }

    private void pickProjectFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION |
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, PICK_PROJECT_FOLDER);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_PROJECT_FOLDER || resultCode != RESULT_OK ||
                data == null || data.getData() == null) return;

        Uri tree = data.getData();
        int flags = data.getFlags() &
                (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            getContentResolver().takePersistableUriPermission(tree, flags);
        } catch (Exception ignored) {
        }

        String path = toSharedStoragePath(tree);
        if (path == null) {
            toast("Choose a folder from shared internal storage or an SD card.");
            return;
        }

        if (!hasChild(tree, "app.py")) {
            new AlertDialog.Builder(this)
                    .setTitle("app.py not found")
                    .setMessage("Choose the project folder that directly contains app.py.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }

        showProjectDetailsDialog(tree, path);
    }

    private void showProjectDetailsDialog(Uri tree, String path) {
        LinearLayout form = column();
        form.setPadding(dp(20), dp(8), dp(20), 0);

        EditText name = new EditText(this);
        name.setSingleLine(true);
        name.setHint("Project name");
        name.setText("My Python Project");
        form.addView(name);

        EditText port = new EditText(this);
        port.setSingleLine(true);
        port.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        port.setHint("Server port (example: 8000)");
        port.setText("8000");
        form.addView(port);

        String extra = hasChild(tree, "requirements.txt")
                ? "requirements.txt detected — packages will install automatically."
                : "No requirements.txt found — only app.py will run.";
        form.addView(text(extra, 12, MUTED, false));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Add Python project")
                .setView(form)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save project", null)
                .create();

        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String projectName = name.getText().toString().trim();
            int serverPort;
            try {
                serverPort = Integer.parseInt(port.getText().toString().trim());
            } catch (Exception e) {
                port.setError("Enter a valid port");
                return;
            }

            if (projectName.isEmpty()) {
                name.setError("Enter a project name");
                return;
            }
            if (serverPort < 1 || serverPort > 65535) {
                port.setError("Port must be 1–65535");
                return;
            }

            Project project = new Project(
                    UUID.randomUUID().toString(), projectName, path, tree.toString(),
                    serverPort, hasChild(tree, "requirements.txt"));
            projects.add(project);
            saveProjects();
            dialog.dismiss();
            renderProjects();
            toast("Project saved");
        }));
        dialog.show();
    }

    private void startProject(Project project, TextView status) {
        if (!checkConnectionReady()) return;
        try {
            sendController("start", project);
            status.setText("STARTING…");
            status.setTextColor(BLUE);
            waitForServer(project, status, 0);
        } catch (Exception e) {
            showConnectionError(e);
        }
    }

    private void stopProject(Project project, TextView status) {
        if (!checkConnectionReady()) return;
        try {
            sendController("stop", project);
            status.setText("STOPPING…");
            status.setTextColor(MUTED);
            handler.postDelayed(() -> updateStatus(project, status), 1500);
            toast("Stop command sent");
        } catch (Exception e) {
            showConnectionError(e);
        }
    }

    private void sendController(String action, Project project) {
        Intent intent = new Intent();
        intent.setClassName(TERMUX_PACKAGE, "com.termux.app.RunCommandService");
        intent.setAction("com.termux.RUN_COMMAND");
        intent.putExtra("com.termux.RUN_COMMAND_PATH", TERMUX_PYTHON);
        intent.putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[]{
                "-c", CONTROL_SCRIPT, action, project.path, String.valueOf(project.port)
        });
        intent.putExtra("com.termux.RUN_COMMAND_WORKDIR", TERMUX_HOME);

        // Explicit modern runner selection. Keep the legacy boolean as a compatibility
        // fallback for older Termux releases that do not read RUN_COMMAND_RUNNER.
        intent.putExtra("com.termux.RUN_COMMAND_RUNNER", "app-shell");
        intent.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
        intent.putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL",
                "Python Studio " + action.toUpperCase(Locale.ROOT) + ": " + project.name);
        intent.putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION",
                action.equals("start")
                        ? "Starts this Python project as a Termux-managed background task."
                        : "Stops this Python project's server process.");

        startService(intent);
    }

    private void waitForServer(Project project, TextView status, int attempt) {
        new Thread(() -> {
            boolean open = portOpen(project.port);
            runOnUiThread(() -> {
                if (isFinishing()) return;

                if (open) {
                    status.setText("● RUNNING");
                    status.setTextColor(GREEN);
                    openBrowser(project.port);
                    toast("Server is running — opening browser");
                } else if (attempt >= 180) {
                    status.setText("NOT DETECTED");
                    status.setTextColor(Color.rgb(165, 91, 54));
                    showProjectLog(project);
                } else {
                    status.setText(attempt > 5 ? "STARTING… " + (attempt + 1) + "s" : "STARTING…");
                    handler.postDelayed(() -> waitForServer(project, status, attempt + 1), 1000);
                }
            });
        }).start();
    }

    private boolean portOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 250);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void openBrowser(int port) {
        Uri url = Uri.parse("http://127.0.0.1:" + port + "/");
        Intent chrome = new Intent(Intent.ACTION_VIEW, url);
        chrome.setPackage("com.android.chrome");
        try {
            startActivity(chrome);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, url));
            } catch (Exception ignored) {
                toast("Browser could not be opened");
            }
        }
    }

    private void showProjectLog(Project project) {
        String log = readProjectLog(project);
        if (log.length() > 9000) log = log.substring(log.length() - 9000);
        if (log.trim().isEmpty()) {
            log = "No log output was found. Check that Termux is connected and that the selected port matches your app.py server.";
        }

        TextView body = text(log, 11, TEXT, false);
        body.setTypeface(Typeface.MONOSPACE);
        body.setPadding(dp(16), dp(12), dp(16), dp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        new AlertDialog.Builder(this)
                .setTitle("Startup log")
                .setView(scroll)
                .setPositiveButton("Close", null)
                .show();
    }

    private String readProjectLog(Project project) {
        try {
            Uri tree = Uri.parse(project.treeUri);
            String rootId = DocumentsContract.getTreeDocumentId(tree);
            Uri file = DocumentsContract.buildDocumentUriUsingTree(tree, rootId + "/.python-studio.log");
            try (InputStream in = getContentResolver().openInputStream(file);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = in.read(buffer)) > 0) out.write(buffer, 0, count);
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
            return "";
        }
    }

    private boolean checkConnectionReady() {
        try {
            getPackageManager().getPackageInfo(TERMUX_PACKAGE, 0);
        } catch (Exception e) {
            new AlertDialog.Builder(this)
                    .setTitle("Termux not found")
                    .setMessage("Install the official Termux app first, open it once, and run the one-time setup command shown on this screen.")
                    .setPositiveButton("OK", null)
                    .show();
            return false;
        }

        if (getPackageManager().checkPermission(RUN_PERMISSION, getPackageName()) != PackageManager.PERMISSION_GRANTED) {
            new AlertDialog.Builder(this)
                    .setTitle("Permission required")
                    .setMessage("Allow “Run commands in Termux environment” for Python Studio in Android Settings → Apps → Python Studio → Permissions → Additional permissions. Then return here.")
                    .setPositiveButton("Open settings", (d, w) -> openOwnAppSettings())
                    .setNegativeButton("Cancel", null)
                    .show();
            return false;
        }
        return true;
    }

    private void openOwnAppSettings() {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()));
        startActivity(intent);
    }

    private void showConnectionError(Exception e) {
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        new AlertDialog.Builder(this)
                .setTitle("Termux connection failed")
                .setMessage(message + "\n\nCheck that allow-external-apps=true is enabled in Termux and Python Studio has the Run commands in Termux permission.")
                .setPositiveButton("OK", null)
                .show();
    }

    private boolean hasChild(Uri tree, String name) {
        Cursor cursor = null;
        try {
            String documentId = DocumentsContract.getTreeDocumentId(tree);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId);
            cursor = getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (cursor == null) return false;

            int index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            while (cursor.moveToNext()) {
                if (index >= 0 && name.equals(cursor.getString(index))) return true;
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        return false;
    }

    private String toSharedStoragePath(Uri tree) {
        try {
            if (!"com.android.externalstorage.documents".equals(tree.getAuthority())) return null;

            String id = DocumentsContract.getTreeDocumentId(tree);
            int colon = id.indexOf(':');
            if (colon <= 0) return null;

            String volume = id.substring(0, colon);
            String relative = id.substring(colon + 1);
            String base = "primary".equalsIgnoreCase(volume)
                    ? "/storage/emulated/0"
                    : "/storage/" + volume;
            String result = relative.isEmpty() ? base : base + "/" + relative;
            if (result.contains("/../") || result.endsWith("/..")) return null;
            return result;
        } catch (Exception e) {
            return null;
        }
    }

    private void loadProjects() {
        projects.clear();
        try {
            JSONArray array = new JSONArray(preferences.getString(PROJECTS_KEY, "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);
                projects.add(new Project(
                        item.getString("id"),
                        item.getString("name"),
                        item.getString("path"),
                        item.getString("treeUri"),
                        item.getInt("port"),
                        item.optBoolean("hasRequirements", false)));
            }
        } catch (Exception ignored) {
        }
    }

    private void saveProjects() {
        JSONArray array = new JSONArray();
        for (Project project : projects) {
            JSONObject item = new JSONObject();
            try {
                item.put("id", project.id);
                item.put("name", project.name);
                item.put("path", project.path);
                item.put("treeUri", project.treeUri);
                item.put("port", project.port);
                item.put("hasRequirements", project.hasRequirements);
            } catch (Exception ignored) {
            }
            array.put(item);
        }
        preferences.edit().putString(PROJECTS_KEY, array.toString()).apply();
    }

    private LinearLayout sectionTitle(String left, String right) {
        LinearLayout line = row();
        TextView a = text(left, 11, MUTED, true);
        TextView b = text(right, 11, BLUE, true);
        line.addView(a, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        line.addView(b);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(24);
        lp.bottomMargin = dp(10);
        line.setLayoutParams(lp);
        return line;
    }

    private LinearLayout card() {
        LinearLayout box = column();
        box.setPadding(dp(16), dp(16), dp(16), dp(16));
        box.setBackground(round(Color.WHITE, 17, LINE, 1));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        box.setLayoutParams(lp);
        return box;
    }

    private TextView chip(String label) {
        TextView view = text(label, 10, MUTED, true);
        view.setPadding(dp(8), dp(5), dp(8), dp(5));
        view.setBackground(round(Color.rgb(243, 246, 250), 20));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(7);
        view.setLayoutParams(lp);
        return view;
    }

    private Button button(String label, int background, int foreground) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(12);
        b.setTextColor(foreground);
        b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        b.setBackground(round(background, 12));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(11), dp(7), dp(11), dp(7));
        return b;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private LinearLayout row() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        return box;
    }

    private LinearLayout column() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    private GradientDrawable round(int color, int radius, int stroke, int width) {
        GradientDrawable d = round(color, radius);
        d.setStroke(dp(width), stroke);
        return d;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private static final class Project {
        final String id;
        final String name;
        final String path;
        final String treeUri;
        final int port;
        final boolean hasRequirements;

        Project(String id, String name, String path, String treeUri, int port, boolean hasRequirements) {
            this.id = id;
            this.name = name;
            this.path = path;
            this.treeUri = treeUri;
            this.port = port;
            this.hasRequirements = hasRequirements;
        }
    }
}
