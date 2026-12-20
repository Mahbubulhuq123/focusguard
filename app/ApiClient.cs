using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Text;
using System.Web.Script.Serialization;

namespace FocusGuardApp
{
    public sealed class ApiClient
    {
        private readonly string _baseUrl;
        private readonly JavaScriptSerializer _json;
        private string _authToken;

        public ApiClient(string baseUrl)
        {
            _baseUrl = baseUrl.TrimEnd('/');
            _json = new JavaScriptSerializer();
            _json.MaxJsonLength = 8 * 1024 * 1024;
            _authToken = "";
        }

        public bool IsUnlocked
        {
            get { return !string.IsNullOrEmpty(_authToken); }
        }

        public void ClearToken()
        {
            _authToken = "";
        }

        public Dictionary<string, object> GetStatus()
        {
            return Request("GET", "/api/status", null, false);
        }

        public Dictionary<string, object> StartFocus(int minutes, bool customTargets = false, List<string> blockedDomains = null, List<string> blockedApps = null, Dictionary<string, string> appLabels = null)
        {
            var body = new Dictionary<string, object>();
            body["minutes"] = minutes;
            body["customTargets"] = customTargets;
            if (blockedDomains != null && blockedDomains.Count > 0)
            {
                body["blockedDomains"] = blockedDomains;
            }
            if (blockedApps != null && blockedApps.Count > 0)
            {
                body["blockedApps"] = blockedApps;
            }
            if (appLabels != null && appLabels.Count > 0)
            {
                body["appLabels"] = appLabels;
            }
            return Request("POST", "/api/focus/start", body, false);
        }

        public Dictionary<string, object> StartFocusUntil(long untilMs, bool customTargets = false, List<string> blockedDomains = null, List<string> blockedApps = null, Dictionary<string, string> appLabels = null)
        {
            var body = new Dictionary<string, object>();
            body["untilMs"] = untilMs;
            body["customTargets"] = customTargets;
            if (blockedDomains != null && blockedDomains.Count > 0)
            {
                body["blockedDomains"] = blockedDomains;
            }
            if (blockedApps != null && blockedApps.Count > 0)
            {
                body["blockedApps"] = blockedApps;
            }
            if (appLabels != null && appLabels.Count > 0)
            {
                body["appLabels"] = appLabels;
            }
            return Request("POST", "/api/focus/start", body, false);
        }

        public Dictionary<string, object> Login(string password)
        {
            var body = new Dictionary<string, object>();
            body["password"] = password;
            var res = Request("POST", "/api/auth/login", body, false);
            object tokObj;
            if (res.TryGetValue("token", out tokObj) && tokObj != null)
            {
                _authToken = tokObj.ToString();
            }
            return res;
        }

        public void Logout()
        {
            try
            {
                if (IsUnlocked) Request("POST", "/api/auth/logout", new Dictionary<string, object>(), true);
            }
            catch { }
            finally { _authToken = ""; }
        }

        public Dictionary<string, object> PutConfig(Dictionary<string, object> patch)
        {
            return Request("PUT", "/api/config", patch, true);
        }

        public Dictionary<string, object> AddSchedule(string name, string type, string start, string end, List<int> days, string startDate, string endDate, bool repeatMonthly, bool customTargets = false, List<string> blockedDomains = null, List<string> blockedApps = null, Dictionary<string, string> appLabels = null)
        {
            var body = new Dictionary<string, object>();
            body["name"] = name;
            body["type"] = type;
            body["start"] = start;
            body["end"] = end;
            body["days"] = days;
            body["startDate"] = startDate ?? "";
            body["endDate"] = endDate ?? "";
            body["repeatMonthly"] = repeatMonthly;
            body["customTargets"] = customTargets;
            body["blockedDomains"] = blockedDomains ?? new List<string>();
            body["blockedApps"] = blockedApps ?? new List<string>();
            if (appLabels != null && appLabels.Count > 0)
            {
                body["appLabels"] = appLabels;
            }
            return Request("POST", "/api/schedules/add", body, false);
        }

        public Dictionary<string, object> AddUsageLockout(string name, string scope, int limitMinutes, int windowMinutes, int lockoutMinutes, string activeMode, List<int> days, string startDate, string endDate, bool repeatMonthly, bool customTargets = false, List<string> blockedDomains = null, List<string> blockedApps = null, Dictionary<string, string> appLabels = null)
        {
            var body = new Dictionary<string, object>();
            body["name"] = name;
            body["scope"] = scope;
            body["limitMinutes"] = limitMinutes;
            body["windowMinutes"] = windowMinutes;
            body["lockoutMinutes"] = lockoutMinutes;
            body["activeMode"] = activeMode ?? "always";
            body["days"] = days ?? new List<int>();
            body["startDate"] = startDate ?? "";
            body["endDate"] = endDate ?? "";
            body["repeatMonthly"] = repeatMonthly;
            body["customTargets"] = customTargets;
            body["blockedDomains"] = blockedDomains ?? new List<string>();
            body["blockedApps"] = blockedApps ?? new List<string>();
            if (appLabels != null && appLabels.Count > 0)
            {
                body["appLabels"] = appLabels;
            }
            return Request("POST", "/api/usage-lockouts/add", body, false);
        }

        public Dictionary<string, object> AddDomain(string domain)
        {
            var body = new Dictionary<string, object>();
            body["domain"] = domain;
            return Request("POST", "/api/domains/add", body, false);
        }

        public Dictionary<string, object> AddApp(string exe, string name)
        {
            var body = new Dictionary<string, object>();
            body["exe"] = exe;
            body["name"] = name ?? "";
            return Request("POST", "/api/apps/add", body, false);
        }

        public Dictionary<string, object> AddYoutubeChannel(string fieldKey, string input)
        {
            var body = new Dictionary<string, object>();
            body["input"] = input;
            string ep = fieldKey == "blockedChannels" ? "/api/youtube/blocklist/add" : "/api/youtube/whitelist/add";
            return Request("POST", ep, body, false);
        }

        public Dictionary<string, object> ResolveYoutube(string input)
        {
            var body = new Dictionary<string, object>();
            body["input"] = input;
            return Request("POST", "/api/youtube/resolve", body, false);
        }

        public Dictionary<string, object> ImportScannedEducationalChannels()
        {
            return Request("POST", "/api/youtube/subscriptions/import-educational", new Dictionary<string, object>(), false);
        }

        public Dictionary<string, object> RemoveWhitelistedYoutubeChannel(string id, string handle)
        {
            var body = new Dictionary<string, object>();
            body["id"] = id ?? "";
            body["handle"] = handle ?? "";
            return Request("POST", "/api/youtube/whitelist/remove", body, false);
        }

        public Dictionary<string, object> LockShield()
        {
            return Request("POST", "/api/shield/lock", new Dictionary<string, object>(), true);
        }

        public Dictionary<string, object> UnlockExtensions()
        {
            return Request("POST", "/api/shield/unlock-extensions", new Dictionary<string, object>(), true);
        }

        public Dictionary<string, object> StopFocus()
        {
            return Request("POST", "/api/focus/stop", new Dictionary<string, object>(), true);
        }

        public Dictionary<string, object> ClearClockTamper()
        {
            return Request("POST", "/api/clock/clear", new Dictionary<string, object>(), true);
        }

        public Dictionary<string, object> ChangePassword(string currentPassword, string newPassword)
        {
            var body = new Dictionary<string, object>();
            body["currentPassword"] = currentPassword;
            body["newPassword"] = newPassword;
            return Request("POST", "/api/auth/change-password", body, true);
        }

        public Dictionary<string, object> Uninstall(string password)
        {
            var body = new Dictionary<string, object>();
            body["password"] = password;
            return Request("POST", "/api/uninstall", body, false);
        }

        public Dictionary<string, object> DetectPartnerChat(string botToken)
        {
            var body = new Dictionary<string, object>();
            body["botToken"] = botToken;
            return Request("POST", "/api/partner/detect-chat", body, true);
        }

        public Dictionary<string, object> StartRelayTelegramPair()
        {
            return Request("POST", "/api/partner/relay/telegram-start", new Dictionary<string, object>(), true);
        }

        public Dictionary<string, object> CheckRelayTelegramPair(string code)
        {
            var body = new Dictionary<string, object>();
            body["code"] = code;
            return Request("POST", "/api/partner/relay/telegram-status", body, true);
        }

        public Dictionary<string, object> StartManagedPartnerSetup(string provider, string target, string partnerToken, string partnerName)
        {
            var body = new Dictionary<string, object>();
            body["managed"] = true;
            body["provider"] = provider;
            body["chatId"] = target;
            body["email"] = target;
            body["partnerToken"] = partnerToken ?? "";
            body["partnerName"] = partnerName ?? "Partner";
            return Request("POST", "/api/partner/setup-start", body, true);
        }

        public Dictionary<string, object> CompleteInitialSetup()
        {
            return Request("POST", "/api/setup/complete", new Dictionary<string, object>(), true);
        }

        public Dictionary<string, object> EnablePasswordProtection(string password)
        {
            var body = new Dictionary<string, object>();
            body["password"] = password ?? "";
            return Request("POST", "/api/protection/enable", body, true);
        }

        public Dictionary<string, object> DisableUninstallProtection()
        {
            return Request("POST", "/api/protection/disable", new Dictionary<string, object>(), true);
        }

        public Dictionary<string, object> StartPartnerSetup(string provider, string secret, string target, string partnerName, string senderEmail, string emailService)
        {
            var body = new Dictionary<string, object>();
            body["provider"] = provider;
            body["emailService"] = emailService ?? "";
            body["botToken"] = secret;
            body["appPassword"] = secret;
            body["apiKey"] = secret;
            body["chatId"] = target;
            body["email"] = target;
            body["senderEmail"] = senderEmail ?? "";
            body["partnerName"] = partnerName;
            return Request("POST", "/api/partner/setup-start", body, true);
        }

        public Dictionary<string, object> ConfirmPartnerSetup(string code)
        {
            var body = new Dictionary<string, object>();
            body["code"] = code;
            return Request("POST", "/api/partner/setup-confirm", body, true);
        }

        public Dictionary<string, object> RequestPartnerOtp(string purpose)
        {
            var body = new Dictionary<string, object>();
            body["purpose"] = purpose;
            return Request("POST", "/api/partner/request-otp", body, false);
        }

        public Dictionary<string, object> DisablePartner()
        {
            return Request("POST", "/api/partner/disable", new Dictionary<string, object>(), true);
        }

        public Dictionary<string, object> StartEmergencyEscape()
        {
            return Request("POST", "/api/partner/emergency-start", new Dictionary<string, object>(), false);
        }

        public Dictionary<string, object> CancelEmergencyEscape()
        {
            return Request("POST", "/api/partner/emergency-cancel", new Dictionary<string, object>(), false);
        }

        public Dictionary<string, object> CheckForUpdate()
        {
            return Request("GET", "/api/maintenance/check-update", null, false);
        }

        public Dictionary<string, object> TriggerSelfUpdate(string mode, string downloadUrl)
        {
            string localToken = ReadLocalHeartbeatToken();
            if (string.IsNullOrEmpty(localToken))
            {
                throw new InvalidOperationException("Could not read local FocusGuard token (C:\\ProgramData\\FocusGuard\\extension\\token.json).");
            }
            var headers = new Dictionary<string, string>();
            headers["X-FocusGuard-Token"] = localToken;
            var body = new Dictionary<string, object>();
            body["mode"] = string.IsNullOrEmpty(mode) ? "auto" : mode;
            if (!string.IsNullOrEmpty(downloadUrl))
            {
                body["downloadUrl"] = downloadUrl;
            }
            return Request("POST", "/api/maintenance/self-update", body, false, headers);
        }

        private string ReadLocalHeartbeatToken()
        {
            string[] candidates = new string[] {
                @"C:\ProgramData\FocusGuard\extension\token.json",
                Path.Combine(AppDomain.CurrentDomain.BaseDirectory, @"..\extension\token.json")
            };
            for (int i = 0; i < candidates.Length; i++)
            {
                try
                {
                    if (!File.Exists(candidates[i])) continue;
                    var parsed = _json.Deserialize<Dictionary<string, object>>(File.ReadAllText(candidates[i], Encoding.UTF8));
                    if (parsed == null) continue;
                    object val;
                    if (parsed.TryGetValue("heartbeatToken", out val) && val != null && !string.IsNullOrEmpty(val.ToString()))
                    {
                        return val.ToString();
                    }
                    if (parsed.TryGetValue("token", out val) && val != null && !string.IsNullOrEmpty(val.ToString()))
                    {
                        return val.ToString();
                    }
                }
                catch { }
            }
            return "";
        }

        public string SerializeJson(object obj)
        {
            return _json.Serialize(obj);
        }

        public Dictionary<string, object> DeserializeDict(string text)
        {
            return _json.Deserialize<Dictionary<string, object>>(text);
        }

        private Dictionary<string, object> Request(string method, string path, object body, bool requireAuth)
        {
            return Request(method, path, body, requireAuth, null);
        }

        private Dictionary<string, object> Request(string method, string path, object body, bool requireAuth, Dictionary<string, string> extraHeaders)
        {
            var req = (HttpWebRequest)WebRequest.Create(_baseUrl + path);
            req.Method = method;
            req.Timeout = 15000;
            req.ReadWriteTimeout = 15000;
            req.Accept = "application/json";
            req.Proxy = null;

            if (requireAuth && !string.IsNullOrEmpty(_authToken))
            {
                req.Headers["Authorization"] = "Bearer " + _authToken;
            }
            if (extraHeaders != null)
            {
                foreach (var kv in extraHeaders)
                {
                    req.Headers[kv.Key] = kv.Value;
                }
            }

            if (body != null)
            {
                byte[] data = Encoding.UTF8.GetBytes(_json.Serialize(body));
                req.ContentType = "application/json; charset=utf-8";
                req.ContentLength = data.Length;
                using (Stream s = req.GetRequestStream())
                {
                    s.Write(data, 0, data.Length);
                }
            }

            try
            {
                using (var resp = (HttpWebResponse)req.GetResponse())
                using (var sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                {
                    string text = sr.ReadToEnd();
                    if (string.IsNullOrWhiteSpace(text)) return new Dictionary<string, object>();
                    var parsed = _json.Deserialize<Dictionary<string, object>>(text);
                    return parsed ?? new Dictionary<string, object>();
                }
            }
            catch (WebException ex)
            {
                string errMsg = ex.Message;
                var httpResp = ex.Response as HttpWebResponse;
                if (httpResp != null)
                {
                    if ((int)httpResp.StatusCode == 401 && requireAuth)
                    {
                        _authToken = "";
                    }
                    try
                    {
                        using (var sr = new StreamReader(httpResp.GetResponseStream(), Encoding.UTF8))
                        {
                            string raw = sr.ReadToEnd();
                            var parsed = _json.Deserialize<Dictionary<string, object>>(raw);
                            object msgObj;
                            if (parsed != null && parsed.TryGetValue("error", out msgObj) && msgObj != null)
                            {
                                errMsg = msgObj.ToString();
                            }
                        }
                    }
                    catch { }
                }
                else
                {
                    errMsg = "FocusGuard service is not responding on 127.0.0.1:48291.";
                }
                throw new InvalidOperationException(errMsg);
            }
        }
    }
}
