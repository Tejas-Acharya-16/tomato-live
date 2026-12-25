#!/usr/bin/env bash
# Run in Azure Cloud Shell (Bash), from a clone of this repository:
#   WEBHOOK_SECRET=<from the problem statement> bash deploy/azure.sh
# Creates one small VM in resource group tomato-india, opens ports 22, 80 and 443, and deploys the
# latest commit from GitHub. Running it again redeploys. To delete everything: az group delete -n tomato-india
set -euo pipefail

: "${WEBHOOK_SECRET:?put WEBHOOK_SECRET=... in front of the command; the value is in the problem statement}"
repo=${REPO_URL:-$(git -C "$(dirname "$0")/.." remote get-url origin)}
group=tomato-india
user=azureuser

if [ -z "${LLM_API_KEY+x}" ]; then
  read -rsp "Gemini API key (paste it and press Enter, or just press Enter to skip): " LLM_API_KEY
  echo
fi

vm=$(az vm list -g "$group" --query "[0].name" -o tsv 2>/dev/null || true)
if [ -z "$vm" ]; then
  # A student subscription may use only a few regions, and they differ between accounts.
  allowed=$(az policy assignment list --query "[].parameters.listOfAllowedLocations.value[]" -o tsv 2>/dev/null || true)
  preferred="indiasouthcentral centralindia southindia southeastasia koreacentral japaneast uaenorth"
  regions=""
  skip=eastasia # Hong Kong: the Gemini API refuses calls from there
  for r in $preferred; do
    if [ -z "$allowed" ] || grep -qx "$r" <<<"$allowed"; then regions+=" $r"; fi
  done
  for r in $allowed; do
    grep -qw "$r" <<<"$preferred $skip" || regions+=" $r"
  done
  label="tomato-live-$(az account show --query id -o tsv | cut -c1-8)"
  # A new subscription has to switch these services on once.
  az provider register -n Microsoft.Compute --wait -o none
  az provider register -n Microsoft.Network --wait -o none

  for region in $regions; do
    for size in ${VM_SIZE:-Standard_B2s Standard_B2als_v2 Standard_B2ls_v2}; do
      echo "Trying $size in $region..."
      az group show -n "$group" >/dev/null 2>&1 || az group create -n "$group" -l "$region" -o none
      if az vm create -g "$group" -n "tomato-$region" -l "$region" --image Ubuntu2404 --size "$size" \
          --admin-username "$user" --generate-ssh-keys --storage-sku StandardSSD_LRS \
          --public-ip-sku Standard --public-ip-address-dns-name "$label" -o none 2>/tmp/vm.err; then
        vm="tomato-$region"
        break 2
      fi
      tail -n 1 /tmp/vm.err | cut -c1-200
    done
  done
  [ -n "$vm" ] || { echo "No region and size worked. Last error:"; cat /tmp/vm.err; exit 1; }
  az vm open-port -g "$group" -n "$vm" --port 80,443 --priority 900 -o none
else
  # A later Cloud Shell session may no longer have the key made the first time.
  [ -f ~/.ssh/id_rsa.pub ] || ssh-keygen -q -t rsa -b 3072 -N '' -f ~/.ssh/id_rsa
  az vm user update -g "$group" -n "$vm" -u "$user" --ssh-key-value "$(cat ~/.ssh/id_rsa.pub)" -o none
fi

# Asked one at a time: the column order of a combined query is not something to rely on.
ip=$(az vm show -d -g "$group" -n "$vm" --query publicIps -o tsv)
host=$(az vm show -d -g "$group" -n "$vm" --query fqdns -o tsv)
[ -n "$host" ] || { echo "The server has no DNS name. Delete it with: az group delete -n $group"; exit 1; }
echo "Server: $ip ($host). Deploying; the first build takes several minutes."

connect=(ssh -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10 "$user@$ip")
for _ in $(seq 1 30); do "${connect[@]}" true 2>/dev/null && break; sleep 5; done

# The secrets travel inside the script on standard input, not as command arguments.
"${connect[@]}" bash -s <<REMOTE
set -euo pipefail
cloud-init status --wait >/dev/null 2>&1 || true
if [ -d tomato-live ]; then git -C tomato-live pull -q --ff-only </dev/null
else git clone -q $(printf %q "$repo") tomato-live </dev/null; fi
cd tomato-live
WEBHOOK_SECRET=$(printf %q "$WEBHOOK_SECRET") LLM_API_KEY=$(printf %q "$LLM_API_KEY") bash deploy/setup.sh $(printf %q "$host") </dev/null
REMOTE

echo "Waiting for the HTTPS certificate..."
for _ in $(seq 1 30); do
  curl -fs "https://$host/health" >/dev/null && { echo; echo "LIVE: https://$host   (API docs: https://$host/docs)"; exit 0; }
  sleep 5
done
echo "The app is running but https://$host does not answer yet. Check again in a few minutes."
exit 1
