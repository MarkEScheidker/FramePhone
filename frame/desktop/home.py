"""The user-facing desktop window. Diagnostics stay behind Ctrl+Shift+D."""
import time
import tkinter as tk
from tkinter import messagebox, ttk


class Home:
    def __init__(self, app, dashboard):
        self.app, self.dashboard = app, dashboard
        self.phone = app.phone_panel
        self.form = None
        self.root = app.root
        self.body = ttk.Frame(self.root, padding=(32, 25))
        self.body.pack(fill='both', expand=True)
        self.root.bind('<Control-Shift-D>', self.toggle)
        self.root.bind('<Escape>', lambda _: self.toggle() if dashboard.winfo_manager() else None)
        self.root.geometry('460x485')
        self.root.minsize(440, 465)
        ttk.Label(self.body, text='FramePhone', font=('sans', 14, 'bold')).pack(anchor='w')
        self.icon = tk.Canvas(self.body, width=100, height=94, highlightthickness=0,
                              background=ttk.Style().lookup('TFrame', 'background'))
        self.icon.pack(pady=(16, 6))
        self.icon.create_rectangle(29, 9, 70, 82, width=3, outline='#345568')
        self.icon.create_line(44, 75, 55, 75, width=3, fill='#345568')
        self.dot = self.icon.create_oval(54, 47, 85, 78, outline='', fill='#648293')
        self.title = ttk.Label(self.body, font=('sans', 18, 'bold'), anchor='center')
        self.title.pack(fill='x')
        self.hint = ttk.Label(self.body, wraplength=360, justify='center', anchor='center')
        self.hint.pack(fill='x', pady=12)
        self.action = ttk.Frame(self.body)
        self.action.pack()
        self.footer = ttk.Frame(self.body)
        self.footer.pack(side='bottom')
        self.last = None
        self.refresh()

    def toggle(self, event=None):
        if self.dashboard.winfo_manager():
            self.dashboard.pack_forget()
            self.body.pack(fill='both', expand=True)
            self.root.geometry('460x485')
        else:
            self.body.pack_forget()
            self.dashboard.pack(fill='both', expand=True)
            self.root.geometry('980x820')

    def forget(self):
        if messagebox.askyesno('Forget phone?', 'You’ll need to pair again. Also remove this headset in Wireless debugging on the phone to revoke access.'):
            self.phone.forget()

    def setup(self):
        link = self.phone.link
        mirror = link.mirror if link else None
        if not self.phone.connected or not mirror:
            return
        if self.form:
            self.form.lift()
            return
        dialog = self.form = tk.Toplevel(self.root)
        dialog.title('Wireless mirroring')
        dialog.transient(self.root)
        box = ttk.Frame(dialog, padding=22)
        box.pack(fill='both', expand=True)
        ttk.Label(box, text='Pair your screen', font=('sans', 16, 'bold')).pack(anchor='w')
        ttk.Label(box, wraplength=380, text=(
            'Wireless debugging gives this headset broad access to your phone. Use trusted Wi-Fi only.\n\n'
            'On your phone, open Developer options → Wireless debugging → Pair device with pairing code. '
            'Check that the address starts with '+mirror.host+': then enter the port after the colon and the code.')).pack(pady=12)
        port, code = ttk.Entry(box), ttk.Entry(box, show='•')
        for label, entry in [('Pairing port', port), ('Six-digit code', code)]:
            ttk.Label(box, text=label).pack(anchor='w')
            entry.pack(fill='x', pady=(3, 8))
        if mirror.enabled:
            ttk.Label(box, wraplength=380, text='Already paired? For manual connection, enter the port on the main Wireless debugging page and leave the code blank.').pack()
        result = ttk.Label(box, wraplength=380)
        result.pack(pady=8)

        def submit():
            try:
                mirror.setup(port.get().strip(), code.get().strip())
                code.delete(0, 'end')
                check()
            except ValueError as error:
                result.configure(text=str(error))

        def check():
            result.configure(text=mirror.message)
            button.configure(state='disabled' if mirror.busy else 'normal')
            if mirror.busy:
                dialog.after(150, check)

        button = ttk.Button(box, text='Connect', command=submit)
        button.pack(fill='x')
        ttk.Button(box, text='Close', command=dialog.destroy).pack(pady=(6, 0))
        port.focus_set()

    def state(self):
        p, app = self.phone, self.app
        if p.forget_pending:
            return 'Forgetting phone…', 'Closing the connection safely.', []
        if p.paused:
            return 'Disconnected', 'Automatic connection is paused.', [('Connect', p.resume)]
        if p.pairing_request:
            if p.pairing_accept.instate(['disabled']):
                return 'Check your phone', 'Confirm the matching code on your phone.', [('Cancel', lambda: p.answer_pairing(False))]
            return 'Do the codes match?', p.pairing_code.get()+'\n\nCompare this code with the one on your phone.', [
                ('Codes match', lambda: p.answer_pairing(True)), ('Reject', lambda: p.answer_pairing(False))]
        if not p.connected:
            if p.failure:
                return 'Check pairing', 'Reconnect the phone. If this continues, forget the pairing on both devices and pair again.', [('Retry', p.resume)]
            if p.retry_timer:
                return 'Reconnecting…', 'Use the same Wi-Fi on both devices. We’ll keep trying.', [('Retry now', p.resume)]
            if p.bluetooth_status.get().startswith('Bluetooth unavailable'):
                return 'Check Bluetooth', 'Turn on Bluetooth on both devices. We’ll retry automatically.', []
            if not p.saved:
                return 'Pair your phone', 'Open FramePhone on Android, enter your phone dimensions and tap Pair headset. Select Steam Frame.', []
            return 'Looking for your phone', 'Unlock your phone, open FramePhone and tap Connect. Keep both devices on the same Wi-Fi.', []
        link = p.link
        mirror, video = link.mirror, link.video
        if not mirror:
            return 'Tracking only', 'Update FramePhone on your phone and reconnect to share your screen.', []
        if not mirror.enabled:
            return 'Phone connected', 'On Android, tap Set up wireless mirroring. Keep the pairing code open while you enter it here.', [('Set up mirroring', self.setup)]
        if not app.factories or 'camera' not in app.processes:
            return 'Check cameras', 'Approve the camera request on Steam Frame. If it didn’t appear, try again.', [('Retry cameras', app.enable_cameras)]
        if not app.presence['available'] or time.monotonic_ns()-app.presence['updated_host_monotonic_ns'] > 1_000_000_000:
            return 'Waiting for SteamVR', 'Start SteamVR on your headset. We’ll connect automatically.', []
        if not app.presence['worn']:
            return 'Ready', 'Put on your headset to start mirroring.', []
        if not link.can_mirror():
            return 'Screen paused', 'Unlock your phone and keep the screen on.', []
        if not app.tracking_panel.handoff_active:
            return 'Align your phone', 'Hold your phone in view. If no marker appears, open FramePhone and tap Retry tracking.', []
        if not video or not video.streaming:
            return 'Connecting screen', video.status if video else 'Waiting for tracking…', [('Check mirroring', self.setup)]
        return 'Screen mirrored', 'Tracking is active. Lock your phone to pause sharing.', []

    def refresh(self):
        if self.app.closing:
            return
        self.root.after(200, self.refresh)
        p = self.phone
        if self.form and (not self.form.winfo_exists() or not p.connected):
            if self.form.winfo_exists():
                self.form.destroy()
            self.form = None
        title, hint, actions = self.state()
        state = title, hint, p.connected, p.saved, p.paused, id(p.pairing_request)
        if self.last != state:
            self.last = state
            self.title.configure(text=title)
            self.hint.configure(text=hint)
            self.icon.itemconfigure(self.dot, fill='#148269' if p.connected else '#648293')
            for parent in (self.action, self.footer):
                for child in parent.winfo_children():
                    child.destroy()
            for label, fn in actions:
                ttk.Button(self.action, text=label, command=fn, padding=9).pack(side='left', padx=4)
            if p.saved and not p.forget_pending:
                if not p.paused:
                    ttk.Button(self.footer, text='Disconnect', command=p.pause).pack(side='left', padx=4)
                ttk.Button(self.footer, text='Forget phone', command=self.forget).pack(side='left', padx=4)
