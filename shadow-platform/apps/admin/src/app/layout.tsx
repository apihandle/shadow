import type { ReactNode } from "react";
import "./globals.css";
export const metadata = {
  title: "Shadow Super Admin — Control Center",
  description: "Mission-critical control center for the Shadow offline AI ecosystem.",
  robots: { index: false, follow: false },
};
export default function RootLayout({ children }: { children: ReactNode }) {
  return <html lang="en"><body>{children}</body></html>;
}
