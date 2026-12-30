// The vault outside Cloudflare: workerd in a container (see README.md). The
// Cloudflare deployments do not build this file.
//
// It does the two things Cloudflare does around the Worker: it sets
// CF-Connecting-IP, and it serves the dashboard files as the ASSETS binding.
import worker from "../src/index";
import type { Env } from "../src/env";
import { selfHosted } from "./host";

export { VaultDO } from "../src/vault";
export default selfHosted<Env>(worker);
