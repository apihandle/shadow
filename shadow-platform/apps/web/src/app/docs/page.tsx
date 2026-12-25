import DocsContent from "@/components/DocsContent";
export const metadata = { title: "Shadow Docs — Setup Guide (EN / HI)" };
export default function DocsPage() {
  return (
    <div className="wrap">
      <div className="page-head">
        <h1>Documentation</h1>
        <p>Setup, Restricted Settings unlock, offline verification, SafetyGate and developer notes — in English and Hindi/Hinglish.</p>
      </div>
      <DocsContent />
    </div>
  );
}
