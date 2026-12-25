"use client";
import { useState } from "react";
import { SupportTicketCreateSchema } from "@shadow/shared";
import { API_BASE } from "@/lib/api";

export default function SupportForm() {
  const [state, setState] = useState<"idle" | "sending" | "done" | "maintenance" | "error">("idle");
  const [message, setMessage] = useState("");
  const [ticketId, setTicketId] = useState("");

  async function submit(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const form = new FormData(e.currentTarget);
    const payload = {
      email: String(form.get("email") ?? ""),
      category: String(form.get("category") ?? "BUG"),
      subject: String(form.get("subject") ?? ""),
      message: String(form.get("message") ?? ""),
    };
    const parsed = SupportTicketCreateSchema.safeParse(payload);
    if (!parsed.success) {
      setState("error");
      setMessage(parsed.error.issues[0].message);
      return;
    }
    setState("sending");
    try {
      const res = await fetch(`${API_BASE}/api/v1/public/support`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(parsed.data),
      });
      const data = await res.json().catch(() => ({}));
      if (res.status === 503) {
        setState("maintenance");
        setMessage("Support intake is paused for maintenance. Signed downloads stay online — please retry shortly.");
        return;
      }
      if (!res.ok) {
        setState("error");
        setMessage(data?.error?.message ?? "Could not submit. Please retry.");
        return;
      }
      setTicketId(data.id ?? "");
      setState("done");
    } catch {
      setState("error");
      setMessage("Network error — check your connection and retry.");
    }
  }

  if (state === "done") {
    return (
      <div className="card" style={{ marginBottom: 64 }}>
        <h3><span className="dot" /> Ticket received</h3>
        <p>Reference <span className="mono">{ticketId}</span>. We reply by email.</p>
      </div>
    );
  }
  return (
    <form onSubmit={submit} className="card" style={{ marginBottom: 64, maxWidth: 640 }}>
      {state === "maintenance" && <p className="warn" role="alert">{message}</p>}
      {state === "error" && <p className="bad" role="alert">{message}</p>}
      <label className="field"><span>Email</span>
        <input name="email" type="email" required autoComplete="email" />
      </label>
      <label className="field"><span>Category</span>
        <select name="category" defaultValue="BUG">
          <option value="BUG">Bug report</option>
          <option value="FEATURE">Feature request</option>
          <option value="SECURITY">Security</option>
          <option value="MODEL_REQUEST">Model request</option>
        </select>
      </label>
      <label className="field"><span>Subject</span>
        <input name="subject" required minLength={3} maxLength={200} />
      </label>
      <label className="field"><span>Message</span>
        <textarea name="message" required minLength={10} maxLength={5000} rows={6} />
      </label>
      <button className="btn primary" type="submit" disabled={state === "sending"}>
        {state === "sending" ? "Sending…" : "Submit ticket"}
      </button>
    </form>
  );
}
