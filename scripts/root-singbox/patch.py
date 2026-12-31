"""Fail on upstream drift; this patch only adds fixed, bounded route decision evidence."""
from pathlib import Path
p=Path('route/route.go')
s=p.read_text()
old='selectedRule, _, buffers, _, err := r.matchRule'
assert s.count(old)==1
s=s.replace(old,'selectedRule, selectedRuleIndex, buffers, _, err := r.matchRule')
old='selectedRule, _, _, packetBuffers, err := r.matchRule'
assert s.count(old)==1
s=s.replace(old,'selectedRule, selectedRuleIndex, _, packetBuffers, err := r.matchRule')
# Restrict substitutions to the two real data-plane functions, before pre-match routing.
stop=s.index('func (r *Router) PreMatch') if 'func (r *Router) PreMatch' in s else s.index('\nfunc (r *Router) preMatch')
head,tail=s[:stop],s[stop:]
assert head.count('\t\tcase *R.RuleActionReject:')==2
assert head.count('\t\tcase *R.RuleActionHijackDNS:')==2
for action,tag in [('Reject','reject'),('HijackDNS','dns')]:
 for network,start,end in [('tcp','func (r *Router) routeConnection','func resolveOutbound'),('udp','func (r *Router) routePacketConnection',None)]:
  first=head.index(start)
  last=head.index(end,first) if end else len(head)
  segment=head[first:last]
  token='\t\tcase *R.RuleAction'+action+':'
  assert segment.count(token)==1
  segment=segment.replace(token,token+'\n\t\t\tyuyRootEvidence(metadata.Inbound, "'+network+'", selectedRuleIndex, "'+tag+'")')
  head=head[:first]+segment+head[last:]
for network,needle in [('tcp','\tif outboundHandler, isHandler := outbound.(adapter.ConnectionHandler); isHandler {'),('udp','\tif outboundHandler, isHandler := outbound.(adapter.PacketConnectionHandler); isHandler {')]:
 assert head.count(needle)==1
 head=head.replace(needle,'\tyuyRootEvidence(metadata.Inbound, "'+network+'", selectedRuleIndex, outbound.Tag())\n'+needle)
p.write_text(head+tail)
