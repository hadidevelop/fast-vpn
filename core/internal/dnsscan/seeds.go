package dnsscan

// Seed groups the scanner offers. The Iranian ones are resolvers of
// Iranian ISPs and DNS services and the ranges they sit in; they reach
// name servers abroad even when foreign resolvers are filtered. Not all
// answer from every network, which is what the scan is for.
var (
	// IranResolvers are single well-known addresses.
	IranResolvers = []string{
		"178.22.122.100", "185.51.200.2", // Shecan
		"78.157.42.100", "78.157.42.101", // Electro
		"10.202.10.10", "10.202.10.11", // Radar
		"10.202.10.202", "10.202.10.102", // 403
		"185.55.226.26", "185.55.225.25", // Begzar
		"5.200.200.200",
		"217.218.155.155", "217.218.127.127",
		"2.188.21.130", "2.188.21.131",
		"2.189.44.44",
		"85.15.1.14", "85.15.1.15",
		"194.225.62.80",
		"91.99.101.12",
		"46.224.1.42",
		"80.191.40.41",
	}
	// IranRanges are the /24 networks around them, scanned in full.
	IranRanges = []string{
		"2.188.21.0/24", "2.189.44.0/24", "2.189.1.0/24",
		"5.200.200.0/24",
		"78.157.42.0/24", "185.51.200.0/24", "178.22.122.0/24",
		"10.202.10.0/24",
		"185.55.224.0/24", "185.55.225.0/24", "185.55.226.0/24",
		"217.218.155.0/24", "217.218.127.0/24", "217.218.26.0/24",
		"85.15.1.0/24", "194.225.62.0/24", "80.191.40.0/24",
	}
	// Public are the large public resolvers.
	Public = []string{
		"8.8.8.8", "8.8.4.4",
		"1.1.1.1", "1.0.0.1",
		"9.9.9.9", "149.112.112.112",
		"208.67.222.222", "208.67.220.220",
		"94.140.14.14", "94.140.15.15",
		"76.76.2.0", "76.76.10.0",
		"77.88.8.8", "77.88.8.1",
		"4.2.2.4", "4.2.2.2",
		"64.6.64.6", "64.6.65.6",
		"185.228.168.9", "76.76.19.19",
		"156.154.70.1", "156.154.71.1",
		"8.26.56.26", "8.20.247.20",
	}
)

// Seeds names the built-in groups the API takes.
func Seeds(groups []string) []string {
	var out []string
	for _, g := range groups {
		switch g {
		case "iran":
			out = append(out, IranResolvers...)
		case "iran_ranges":
			out = append(out, IranRanges...)
		case "public":
			out = append(out, Public...)
		}
	}
	return out
}
