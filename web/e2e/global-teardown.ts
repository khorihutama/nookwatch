import { stopServer } from "./server";

export default function globalTeardown() {
  stopServer();
}
