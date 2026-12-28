// Package api holds only the fields that the connection code reads. The original
// package brings GitHub CLI's whole configuration and keyring handling with it.
package api

const CodespaceStateAvailable = "Available"

type Codespace struct {
	Name               string              `json:"name"`
	State              string              `json:"state"`
	Connection         CodespaceConnection `json:"connection"`
	RuntimeConstraints RuntimeConstraints  `json:"runtime_constraints"`
}

type CodespaceConnection struct {
	TunnelProperties TunnelProperties `json:"tunnelProperties"`
}

type TunnelProperties struct {
	ConnectAccessToken     string `json:"connectAccessToken"`
	ManagePortsAccessToken string `json:"managePortsAccessToken"`
	ServiceUri             string `json:"serviceUri"`
	TunnelId               string `json:"tunnelId"`
	ClusterId              string `json:"clusterId"`
	Domain                 string `json:"domain"`
}

type RuntimeConstraints struct {
	AllowedPortPrivacySettings []string `json:"allowed_port_privacy_settings"`
}
