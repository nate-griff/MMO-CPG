// TESTS ONLY. The test routes behind the self-hosted entry (../selfhost). The
// test run mounts this bundle into the image; the image never holds it.
import { selfHosted } from "../selfhost/host";
import worker, { TestVaultDO } from "./index";

// The shipped config names VaultDO; wrangler.test.jsonc, which bundles this, TestVaultDO.
export { TestVaultDO, TestVaultDO as VaultDO };
export default selfHosted(worker);
