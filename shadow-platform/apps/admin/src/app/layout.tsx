import type { ReactNode } from "react";
import "./globals.css";
export const metadata = {
  title: "Nova Super Admin — Control Center",
  description: "Mission-critical control center for the Nova by Dark Shadow offline AI ecosystem.",
  robots: { index: false, follow: false },
};
// Apply saved theme before paint to avoid a flash.
const themeScript = `try{if(localStorage.getItem("nova-admin-theme")==="light")document.documentElement.dataset.theme="light"}catch(e){}`;
export default function RootLayout({ children }: { children: ReactNode }) {
  return (
    <html lang="en" suppressHydrationWarning>
      <body>
        <script dangerouslySetInnerHTML={{ __html: themeScript }} />
        {children}
      </body>
    </html>
  );
}
