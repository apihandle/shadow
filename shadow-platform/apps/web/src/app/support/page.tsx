import SupportForm from "@/components/SupportForm";
export const metadata = { title: "Shadow Support" };
export default function SupportPage() {
  return (
    <div className="wrap">
      <div className="page-head">
        <h1>Support</h1>
        <p>Bug reports, feature requests, security reports and model requests go straight to the control plane ticket queue.</p>
      </div>
      <SupportForm />
    </div>
  );
}
