<?xml version="1.1" encoding="UTF-8"?>
<xsl:stylesheet xmlns="http://www.w3.org/2005/xpath-functions" xmlns:stroom="stroom" xmlns:xsl="http://www.w3.org/1999/XSL/Transform" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xmlns:plan="urn:stroom:index-plan" xmlns:xs="http://www.w3.org/2001/XMLSchema" xpath-default-namespace="event-logging:3" exclude-result-prefixes="plan xs" version="3.0">
  <xsl:template match="/Events">
    <array xsi:schemaLocation="http://www.w3.org/2005/xpath-functions file://xpath-functions.xsd">
      <xsl:apply-templates select="Event"/>
    </array>
  </xsl:template>
  <!-- Each Event: one document for the index acme-{_kind}-v1 -->
  <xsl:template match="Event">
    <map>
      <string key="_kind">
        <xsl:value-of select="plan:variable_kind(.)"/>
      </string>
      <xsl:if test="@StreamId">
        <number key="StreamId">
          <xsl:value-of select="@StreamId"/>
        </number>
      </xsl:if>
      <xsl:if test="@EventId">
        <number key="EventId">
          <xsl:value-of select="@EventId"/>
        </number>
      </xsl:if>
      <xsl:if test="EventTime/TimeCreated">
        <string key="@timestamp">
          <xsl:value-of select="EventTime/TimeCreated"/>
        </string>
      </xsl:if>
      <xsl:apply-templates select="." mode="user"/>
      <xsl:apply-templates select="." mode="source"/>
      <xsl:apply-templates select="." mode="http"/>
      <xsl:apply-templates select="." mode="event"/>
      <xsl:apply-templates select="." mode="acme"/>
      <xsl:if test="EventDetail/Description">
        <string key="message">
          <xsl:value-of select="EventDetail/Description"/>
        </string>
      </xsl:if>
    </map>
  </xsl:template>
  <!-- user: user.name from EventSource/User/Id; user.domain from EventSource/User/Domain -->
  <xsl:template match="Event" mode="user">
    <xsl:variable name="user_name" select="EventSource/User/Id"/>
    <xsl:variable name="user_domain" select="EventSource/User/Domain"/>
    <xsl:if test="$user_name or $user_domain">
      <map key="user">
        <xsl:if test="$user_name">
          <string key="name">
            <xsl:value-of select="$user_name"/>
          </string>
        </xsl:if>
        <xsl:if test="$user_domain">
          <string key="domain">
            <xsl:value-of select="$user_domain"/>
          </string>
        </xsl:if>
      </map>
    </xsl:if>
  </xsl:template>
  <!-- source: source.ip from EventSource/Client/IPAddress; source.port from EventSource/Client/Port -->
  <xsl:template match="Event" mode="source">
    <xsl:variable name="source_ip" select="EventSource/Client/IPAddress"/>
    <xsl:variable name="source_port" select="EventSource/Client/Port"/>
    <xsl:if test="$source_ip or $source_port">
      <map key="source">
        <xsl:if test="$source_ip">
          <string key="ip">
            <xsl:value-of select="$source_ip"/>
          </string>
        </xsl:if>
        <xsl:if test="$source_port">
          <number key="port">
            <xsl:value-of select="$source_port"/>
          </number>
        </xsl:if>
      </map>
    </xsl:if>
  </xsl:template>
  <!-- http: http.request.method from EventDetail/*/Resource/HTTPMethod; http.request.body.bytes from
       EventDetail/*/Resource/InboundSize -->
  <xsl:template match="Event" mode="http">
    <xsl:variable name="http_request_method" select="EventDetail/*/Resource/HTTPMethod"/>
    <xsl:variable name="http_request_body_bytes" select="EventDetail/*/Resource/InboundSize"/>
    <xsl:if test="$http_request_method or $http_request_body_bytes">
      <map key="http">
        <map key="request">
          <xsl:if test="($http_request_method)[exists(plan:value-http.request.method(.))]">
            <string key="method">
              <xsl:value-of select="($http_request_method) ! plan:value-http.request.method(.)"/>
            </string>
          </xsl:if>
          <xsl:if test="$http_request_body_bytes">
            <map key="body">
              <number key="bytes">
                <xsl:value-of select="$http_request_body_bytes"/>
              </number>
            </map>
          </xsl:if>
        </map>
      </map>
    </xsl:if>
  </xsl:template>
  <!-- event: event.outcome from EventDetail/*/Outcome/Success -->
  <xsl:template match="Event" mode="event">
    <xsl:variable name="event_outcome" select="EventDetail/*/Outcome/Success"/>
    <xsl:if test="$event_outcome">
      <map key="event">
        <xsl:if test="($event_outcome)[exists(plan:value-event.outcome(.))]">
          <string key="outcome">
            <xsl:value-of select="($event_outcome) ! plan:value-event.outcome(.)"/>
          </string>
        </xsl:if>
      </map>
    </xsl:if>
  </xsl:template>
  <!-- acme: acme.ticket from EventDetail/Data[@Name='ticket']/@Value; acme.ports from
       EventDetail/Data[@Name="port"]/@Value -->
  <xsl:template match="Event" mode="acme">
    <xsl:variable name="acme_ticket" select="EventDetail/Data[@Name='ticket']/@Value"/>
    <xsl:variable name="acme_ports" select="EventDetail/Data[@Name=&quot;port&quot;]/@Value"/>
    <xsl:if test="$acme_ticket or $acme_ports">
      <map key="acme">
        <xsl:if test="$acme_ticket">
          <string key="ticket">
            <xsl:value-of select="$acme_ticket"/>
          </string>
        </xsl:if>
        <xsl:choose>
          <xsl:when test="count($acme_ports) gt 1">
            <array key="ports">
              <xsl:for-each select="$acme_ports">
                <number>
                  <xsl:value-of select="."/>
                </number>
              </xsl:for-each>
            </array>
          </xsl:when>
          <xsl:when test="$acme_ports">
            <number key="ports">
              <xsl:value-of select="$acme_ports"/>
            </number>
          </xsl:when>
        </xsl:choose>
      </map>
    </xsl:if>
  </xsl:template>
  <!-- The plan's function plan:method($m), which its expressions call -->
  <xsl:function name="plan:method" as="xs:string?" visibility="public">
    <xsl:param name="m" as="item()*"/>
    <xsl:sequence select="upper-case(normalize-space(string($m[1])))[. != '']"/>
  </xsl:function>
  <!-- http.request.method: the value written from each value of EventDetail/*/Resource/HTTPMethod: plan:method(.) -->
  <xsl:function name="plan:value-http.request.method" as="item()*" visibility="public">
    <xsl:param name="value" as="item()"/>
    <xsl:sequence select="($value ! (plan:method(.)))[string(.)]"/>
  </xsl:function>
  <!-- event.outcome: the value written from each value of EventDetail/*/Outcome/Success: if (. = 'false') then
       'failure' else 'success' -->
  <xsl:function name="plan:value-event.outcome" as="item()*" visibility="public">
    <xsl:param name="value" as="item()"/>
    <xsl:sequence select="($value ! (if (. = 'false') then 'failure' else 'success'))[string(.)]"/>
  </xsl:function>
  <!-- The index name variable {_kind} of acme-{_kind}-v1, from the Event: when
       exists(EventDetail/*/Resource/HTTPMethod) then plan:method(EventDetail/*/Resource/HTTPMethod); otherwise
       'other' -->
  <xsl:function name="plan:variable_kind" as="item()*" visibility="public">
    <xsl:param name="event" as="item()"/>
    <xsl:sequence select="$event ! ((((if (exists(EventDetail/*/Resource/HTTPMethod)) then (plan:method(EventDetail/*/Resource/HTTPMethod)) else ()) ! replace(lower-case(string(.)), '[\\/*?&quot;&lt;&gt;|,#:\s]', '-'))[. != ''], 'other')[1])"/>
  </xsl:function>
</xsl:stylesheet>
