"""Send and accept a campaign through the local gateway, then check both notification channels."""

import argparse
from datetime import date, timedelta
import json
from urllib.request import urlopen

import money_flow_e2e as flow


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", default="eec59-notification")
    parser.add_argument("--gateway-port", type=int, default=8088)
    parser.add_argument("--provider-port", type=int, default=18089)
    args = parser.parse_args()
    if not args.project.startswith("eec59-notification"):
        parser.error("use an isolated eec59-notification project")

    flow.COMPOSE = [
        "docker", "compose", "-p", args.project,
        "-f", "deploy/compose/docker-compose.yml",
        "-f", "deploy/compose/docker-compose.notification-e2e.yml",
    ]
    provider_url = f"http://127.0.0.1:{args.provider_port}"
    with urlopen(provider_url, timeout=5) as response:
        json.load(response)

    gateway = f"http://localhost:{args.gateway_port}"
    brand, brand_id = flow.register(gateway, "brand")
    creator, creator_id = flow.register(gateway, "creator")
    flow.psql(f"UPDATE creator_profile SET verification_status = 'APPROVED' WHERE user_id = {creator_id}")
    flow.psql("INSERT INTO social_account (creator_id, platform, external_id) "
              f"VALUES ({creator_id}, 'INSTAGRAM', 'notification-e2e-{creator_id}')")
    branch = int(flow.psql(f"SELECT id FROM branch WHERE brand_id = {brand_id} ORDER BY id LIMIT 1"))
    email = flow.psql(f"SELECT email FROM app_user WHERE id = {brand_id}")
    campaign = brand.json("POST", "/api/brand/campaigns/send", {
        "name": "Notification acceptance test",
        "creatorId": creator_id,
        "branchIds": [branch],
        "priceOfferedCents": 10000,
        "startDate": (date.today() + timedelta(days=2)).isoformat(),
        "lastPostingDate": (date.today() + timedelta(days=7)).isoformat(),
        "deliverables": [{"platform": "INSTAGRAM", "type": "REEL", "count": 1}],
        "contentRequirements": "Create a short video.",
    }, expect=(201,))
    campaign_id = campaign["id"]
    creator.json("POST", f"/api/creator/campaigns/{campaign_id}/accept", expect=(204,))
    if flow.psql(f"SELECT status FROM campaign WHERE id = {campaign_id}") != "AWAITING_PAYMENT":
        flow.fail("campaign acceptance did not commit")
    creator.json("POST", f"/api/creator/campaigns/{campaign_id}/accept", expect=(409,))

    def acceptance():
        items = brand.json("GET", "/api/notifications")
        return next((item for item in items if item["campaignId"] == campaign_id
                     and item["type"] == "CAMPAIGN_ACCEPTED"), None)

    notice = flow.wait_for("brand acceptance notification", acceptance, 30)
    if notice["read"]:
        flow.fail("new acceptance notification was already read")
    path = f'/api/notifications/{notice["id"]}/read'
    creator.json("POST", path, expect=(404,))
    brand.json("POST", path, expect=(204,))
    if not acceptance()["read"]:
        flow.fail("brand read state did not persist")
    key = f'eec59-disposable/notification/{notice["id"]}'

    def captured_email():
        with urlopen(provider_url, timeout=5) as response:
            messages = json.load(response)
        if messages["attempts"].get(key) == 2:
            return messages["accepted"][key]
        return None

    delivered = flow.wait_for("email accepted by the fake provider", captured_email, 45)
    link = f"{gateway}/brand/campaigns/{campaign_id}"
    if delivered["to"] != [email] or notice["message"] not in delivered["text"] or link not in delivered["text"]:
        flow.fail("acceptance email recipient, message or deep link is incorrect")
    flow.wait_for("email marked SENT", lambda: flow.psql(
        f'SELECT email_status FROM notification WHERE id = {notice["id"]}') == "SENT", 15)
    brand_acceptances = [item for item in brand.json("GET", "/api/notifications")
                         if item["campaignId"] == campaign_id and item["type"] == "CAMPAIGN_ACCEPTED"]
    if len(brand_acceptances) != 1:
        flow.fail("campaign acceptance notification was duplicated")


if __name__ == "__main__":
    main()
